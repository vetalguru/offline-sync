#!/usr/bin/env bash
# Runs a Samba of its own, with an empty share, for SmbServerTest. Needs the
# samba package and root.
#
#   eval "$(sudo .github/scripts/samba.sh default)" && ./gradlew :smb:test
#
# default   as installed: SMB 2 to 3.1.1
# strict    SMB 3 only, signing and encryption demanded
# old       SMB 2 only, signing demanded
# restart   stops it and starts it again, for the test of a lost connection
set -euo pipefail
dir=/tmp/sync-samba
port=8445

stop() {
  if [ -f "$dir/run/smbd.pid" ]; then kill "$(cat "$dir/run/smbd.pid")" 2> /dev/null || true; sleep 1; fi
}
start() {
  smbd --daemon --configfile="$dir/smb.conf" --log-basename="$dir/log" < /dev/null > /dev/null 2>&1
  for _ in $(seq 1 50); do (: < "/dev/tcp/127.0.0.1/$port") 2> /dev/null && return; sleep 0.2; done
  cat "$dir"/log/* >&2
  exit 1
}

if [ "$1" = restart ]; then stop; start; exit; fi
case "$1" in
  default) global="" ;;
  strict) global=$'server min protocol = SMB3\nserver signing = mandatory\nserver smb encrypt = required' ;;
  old) global=$'server max protocol = SMB2_10\nserver signing = mandatory' ;;
  *) echo "default, strict or old?" >&2; exit 2 ;;
esac
stop
rm -rf /tmp/sync-samba
mkdir -p "$dir"/{run,state,cache,private,log,share/read-only,share/contract}
id syncuser > /dev/null 2>&1 || useradd --no-create-home --shell /usr/sbin/nologin syncuser
chown syncuser "$dir/share" "$dir/share/contract"
cat > "$dir/smb.conf" <<CONF
[global]
smb ports = $port
bind interfaces only = yes
interfaces = lo
map to guest = never
disable spoolss = yes
load printers = no
pid directory = $dir/run
lock directory = $dir/run
state directory = $dir/state
cache directory = $dir/cache
private dir = $dir/private
ncalrpc dir = $dir/run/ncalrpc
$global
[share]
path = $dir/share
read only = no
CONF
printf 'sync-password\nsync-password\n' | smbpasswd -c "$dir/smb.conf" -a -s syncuser > /dev/null
start
echo "export SMB_PORT=$port SMB_RESTART='$(realpath "$0") restart'"
