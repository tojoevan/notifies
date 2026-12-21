#!/bin/bash
# 每日备份 notifies.db，保留最近 7 份。
# crontab 示例：15 3 * * * /bin/bash /www/wwwroot/notifies.study3d.com/backup_db.sh >> /www/logs/notifies-backup.log 2>&1
set -euo pipefail
DB="${NOTIFIES_DB:-/www/wwwroot/notifies.study3d.com/notifies.db}"
DIR="${NOTIFIES_BACKUP_DIR:-/www/backup/notifies}"
mkdir -p "$DIR"
OUT="$DIR/notifies-$(date +%Y%m%d).db"
sqlite3 "$DB" ".backup '$OUT'"
find "$DIR" -name 'notifies-*.db' -mtime +7 -delete
