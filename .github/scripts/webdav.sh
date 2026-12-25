#!/usr/bin/env bash
# Starts a WebDAV server in a container and prints the settings for
# WebDavServerTest:
#
#   env $(.github/scripts/webdav.sh apache) ./gradlew :webdav:test
#   env $(.github/scripts/webdav.sh nextcloud) ./gradlew :webdav:test
#
# apache is what QNAP's QTS uses for WebDAV, too.
set -euo pipefail
port="${2:-8088}"
# Of the container only.
login=sync:sync-password
docker rm -f "sync-$1" > /dev/null 2>&1 || true
case "$1" in
  apache)
    dir=$(mktemp -d)
    cat > "$dir/dav.conf" <<'CONF'
LoadModule dav_module modules/mod_dav.so
LoadModule dav_fs_module modules/mod_dav_fs.so
LoadModule dav_lock_module modules/mod_dav_lock.so
DavLockDB /usr/local/apache2/var/DavLock
Alias /share /dav
<Directory /dav>
  Dav On
  AuthType Basic
  AuthName share
  AuthUserFile /usr/local/apache2/users
  Require valid-user
</Directory>
CONF
    chmod -R a+rX "$dir"
    docker run -d --name sync-apache -p "$port:80" -v "$dir/dav.conf:/dav.conf:ro" httpd:2.4 sh -c '
      mkdir -p /dav/sync /usr/local/apache2/var && chown -R www-data:www-data /dav /usr/local/apache2/var
      htpasswd -bc /usr/local/apache2/users sync sync-password
      cat /dav.conf >> conf/httpd.conf && exec httpd-foreground' > /dev/null
    url="http://127.0.0.1:$port/share/sync/"
    ;;
  nextcloud)
    docker run -d --name sync-nextcloud -p "$port:80" -e SQLITE_DATABASE=nc \
      -e NEXTCLOUD_ADMIN_USER=sync -e NEXTCLOUD_ADMIN_PASSWORD=sync-password \
      -e NEXTCLOUD_TRUSTED_DOMAINS=127.0.0.1 nextcloud:stable-apache > /dev/null
    url="http://127.0.0.1:$port/remote.php/dav/files/sync/sync/"
    ;;
  *) echo "apache or nextcloud?" >&2; exit 2 ;;
esac
# Ready when it lets the user in; then make the folder where it is missing.
for _ in $(seq 1 90); do
  code=$(curl -s -o /dev/null -w '%{http_code}' -u "$login" -X PROPFIND -H 'Depth: 0' "${url%sync/}" || true)
  [ "$code" = 207 ] && break
  sleep 2
done
[ "$code" = 207 ] || { docker logs "sync-$1" >&2; exit 1; }
curl -s -o /dev/null -u "$login" -X MKCOL "$url"
echo "WEBDAV_URL=$url WEBDAV_USER=sync WEBDAV_PASSWORD=sync-password"
