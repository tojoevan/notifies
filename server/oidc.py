"""Study3D ID (OpenID Connect) 登录助手：授权码 + PKCE，服务端换码并验签 ID Token。"""
import base64
import hashlib
import os
import secrets
import time
from dataclasses import dataclass
from urllib.parse import urlencode

import httpx
import jwt


class OidcError(Exception):
    def __init__(self, message: str):
        super().__init__(message)
        self.message = message


@dataclass(frozen=True)
class Config:
    issuer: str
    client_id: str
    client_secret: str
    public_url: str
    redirect_uri: str
    app_redirect_uri: str
    post_logout_uri: str
    scope: str
    cookie_secure: bool

    @property
    def enabled(self) -> bool:
        return bool(self.issuer and self.client_id and self.client_secret and self.public_url)

    @property
    def authorize_endpoint(self) -> str:
        return f"{self.issuer}/oauth/authorize"

    @property
    def token_endpoint(self) -> str:
        return f"{self.issuer}/oauth/token"

    @property
    def jwks_uri(self) -> str:
        return f"{self.issuer}/oauth/jwks"

    @property
    def logout_endpoint(self) -> str:
        return f"{self.issuer}/oauth/logout"


def _truthy(value: str | None, default: bool = False) -> bool:
    if value is None or value == "":
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


def get_config() -> Config:
    public = (os.getenv("NOTIFIES_PUBLIC_URL") or "https://notifies.study3d.com").strip().rstrip("/")
    issuer = (os.getenv("OIDC_ISSUER") or "https://auth.study3d.com").strip().rstrip("/")
    return Config(
        issuer=issuer,
        client_id=(os.getenv("OIDC_CLIENT_ID") or "").strip(),
        client_secret=(os.getenv("OIDC_CLIENT_SECRET") or "").strip(),
        public_url=public,
        redirect_uri=(os.getenv("OIDC_REDIRECT_URI") or f"{public}/auth/callback").strip(),
        app_redirect_uri=(os.getenv("OIDC_APP_REDIRECT_URI") or f"{public}/auth/app-callback").strip(),
        post_logout_uri=(os.getenv("OIDC_POST_LOGOUT_URI") or f"{public}/").strip(),
        scope=(os.getenv("OIDC_SCOPE") or "openid profile email").strip(),
        cookie_secure=_truthy(os.getenv("NOTIFIES_COOKIE_SECURE"), public.startswith("https://")),
    )


def _b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def new_login_material() -> tuple[str, str, str, str]:
    """返回 (state, nonce, code_verifier, code_challenge)。"""
    state = secrets.token_urlsafe(32)
    nonce = secrets.token_urlsafe(32)
    verifier = secrets.token_urlsafe(48)
    challenge = _b64url(hashlib.sha256(verifier.encode("ascii")).digest())
    return state, nonce, verifier, challenge


def build_authorize_url(cfg: Config, redirect_uri: str, state: str, nonce: str, code_challenge: str) -> str:
    params = {
        "response_type": "code",
        "client_id": cfg.client_id,
        "redirect_uri": redirect_uri,
        "scope": cfg.scope,
        "state": state,
        "nonce": nonce,
        "code_challenge": code_challenge,
        "code_challenge_method": "S256",
    }
    return f"{cfg.authorize_endpoint}?{urlencode(params)}"


def exchange_code(cfg: Config, code: str, code_verifier: str, redirect_uri: str) -> dict:
    data = {
        "grant_type": "authorization_code",
        "code": code,
        "redirect_uri": redirect_uri,
        "code_verifier": code_verifier,
    }
    try:
        with httpx.Client(timeout=10.0) as client:
            r = client.post(cfg.token_endpoint, data=data, auth=(cfg.client_id, cfg.client_secret))
    except Exception as exc:
        raise OidcError(f"token endpoint unreachable: {exc}") from exc
    if r.status_code != 200:
        raise OidcError(f"token exchange failed ({r.status_code})")
    payload = r.json()
    if not payload.get("id_token"):
        raise OidcError("id_token missing")
    return payload


_jwks_cache: dict[str, tuple[float, dict]] = {}


def _jwks(cfg: Config) -> dict:
    cached = _jwks_cache.get(cfg.jwks_uri)
    now = time.time()
    if cached and cached[0] > now:
        return cached[1]
    with httpx.Client(timeout=10.0) as client:
        r = client.get(cfg.jwks_uri)
        r.raise_for_status()
        data = r.json()
    _jwks_cache[cfg.jwks_uri] = (now + 300, data)
    return data


def _signing_key(cfg: Config, kid: str | None):
    try:
        keys = jwt.PyJWKSet.from_dict(_jwks(cfg)).keys
    except Exception as exc:
        raise OidcError(f"jwks unavailable: {exc}") from exc
    for key in keys:
        if kid is None or key.key_id == kid:
            return key.key
    raise OidcError("signing key not found")


def verify_id_token(cfg: Config, id_token: str, nonce: str) -> dict:
    try:
        header = jwt.get_unverified_header(id_token)
        key = _signing_key(cfg, header.get("kid"))
        claims = jwt.decode(
            id_token, key, algorithms=["RS256"], audience=cfg.client_id,
            issuer=cfg.issuer, leeway=30,
        )
    except OidcError:
        raise
    except Exception as exc:
        raise OidcError(f"id_token invalid: {exc}") from exc
    if nonce and claims.get("nonce") != nonce:
        raise OidcError("nonce mismatch")
    return claims


def verify_access_token(cfg: Config, token: str) -> dict | None:
    """校验 auth 签发的 access token（/api 的 Bearer JWT）；无效返回 None。"""
    try:
        header = jwt.get_unverified_header(token)
        key = _signing_key(cfg, header.get("kid"))
        claims = jwt.decode(
            token, key, algorithms=["RS256"], audience=cfg.client_id,
            issuer=cfg.issuer, leeway=30,
        )
    except Exception:
        return None
    if claims.get("token_use") != "access":
        return None
    return claims
