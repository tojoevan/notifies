# gunicorn 配置模板 —— 宝塔面板「Python 项目」create 项目后通常会生成同名文件，
# 若面板覆盖，请把关键几项改回以下值（WebSocket 必须用 UvicornWorker）。

# 项目目录
chdir = '/www/wwwroot/notifies.study3d.com'

# 单个 worker：SQLite 单写 + WebSocket 状态在进程内存，多进程会导致状态不一致
workers = 1
threads = 2

user = 'www'

# WebSocket 必需：默认 sync worker 不支持 WS
worker_class = 'uvicorn.workers.UvicornWorker'

# 只监听本机，由 nginx 反代（宝塔面板会自动配）
bind = '127.0.0.1:8301'

pidfile = '/www/wwwroot/notifies.study3d.com/gunicorn.pid'

accesslog = '/www/wwwlogs/python/notifies_study3d_com/gunicorn_access.log'
errorlog = '/www/wwwlogs/python/notifies_study3d_com/gunicorn_error.log'

loglevel = 'info'
