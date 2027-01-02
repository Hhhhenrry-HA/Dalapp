# Only the fixed size and digest of each signed APK asset are substituted.
# No user input or credentials are interpolated into this command.
set -eu
umask 077
export PATH=/usr/bin:/bin LC_ALL=C
case "$(uname -s):$(uname -m)" in
  Linux:x86_64|Linux:amd64) arch=amd64; n=@AMD_SIZE@; pin=@AMD_SHA@ ;;
  Linux:aarch64|Linux:arm64) arch=arm64; n=@ARM_SIZE@; pin=@ARM_SHA@ ;;
  *) printf 'platform\n'; exit 1 ;;
esac
uid=$(id -u)
[ "$(readlink -e -- "$HOME")" = "$HOME" ] && [ "$HOME" != / ] || exit 1
dir=$HOME
while :; do
  [ -d "$dir" ] && [ ! -L "$dir" ] || exit 1
  owner=$(stat -c '%u' -- "$dir")
  [ "$owner" = "$uid" ] || [ "$owner" = 0 ] || exit 1
  [ $((0$(stat -c '%a' -- "$dir") & 022)) = 0 ] || exit 1
  [ "$dir" != / ] || break
  dir=$(dirname -- "$dir")
done
[ "$(stat -c '%u' -- "$HOME")" = "$uid" ] || exit 1
cd "$HOME"
cache=.dalapp-ssh-host
tmp=$(mktemp -d .dalapp-ssh-XXXXXXXXXX)
trap 'rm -f -- "$tmp/host"; rmdir -- "$tmp"' EXIT
check() { printf '%s  %s\n' "$pin" "$1" | sha256sum --status -c -; }
if [ -e "$cache" ] || [ -L "$cache" ]; then
  [ -f "$cache" ] && [ ! -L "$cache" ] && [ "$(stat -c '%u:%a:%h' -- "$cache")" = "$uid:500:1" ] || exit 1
fi
if [ -f "$cache" ] && check "$cache"; then
  cp --reflink=auto -- "$cache" "$tmp/host"
else
  printf 'upload %s\n' "$arch"
  dd iflag=fullblock,count_bytes bs=65536 count="$n" of="$tmp/host" status=none
fi
check "$tmp/host" || exit 1
chmod 500 -- "$tmp/host"
status=0
trap '' HUP
"$tmp/host" @ENTRY@ @MANIFEST@ || status=$?
case "$status" in
  0) if [ ! -f "$cache" ] || ! check "$cache"; then mv -fT -- "$tmp/host" "$cache"; fi ;;
  20) if [ -f "$cache" ] && check "$cache"; then rm -- "$cache"; fi ;;
  *) exit "$status" ;;
esac
