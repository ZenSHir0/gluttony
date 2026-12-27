#!/bin/bash
set -euo pipefail
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
umask 077
root=/var/lib/gluttonyquota
image=$root/media.img
volume=$root/data
unit=var-lib-gluttonyquota-data.mount
die() { echo "Gluttony quota: $*" >&2; exit 1; }
[[ $EUID == 0 ]] || die 'requires root'
if [[ ${1:-} == install ]]; then
    for cmd in losetup mkfs.ext4 fallocate findmnt; do
        command -v "$cmd" >/dev/null || die "missing $cmd (install util-linux and e2fsprogs)"
    done
    if [[ ! -e $root ]]; then
        mkdir -m 700 "$root"
        touch "$root/.gluttony-v1"
    fi
fi
[[ ! -L $root && $(stat -c '%u:%a' "$root") == 0:700 && -f $root/.gluttony-v1 ]] || die 'unmanaged quota directory'
if [[ ${1:-} == install ]]; then
    if [[ ! -e $image ]]; then
        (( $(df -B1 --output=avail "$root" | tail -1) >= 7*1024*1024*1024 )) || die 'need 7 GiB free under /var/lib for first install'
        losetup --find >/dev/null || die 'no loop device available'
        tmp=$(mktemp "$root/image.XXXXXXXX")
        trap 'rm -f -- "$tmp"' EXIT
        fallocate -l 4G "$tmp"
        mkfs.ext4 -q -F -m 0 -E nodiscard -L gluttony "$tmp"
        mv -T "$tmp" "$image"
        trap - EXIT
    fi
    [[ -f $image && ! -L $image && $(stat -c %s "$image") == 4294967296 ]] || die 'invalid image'
    install -m 644 "deploy/$unit" "/etc/systemd/system/$unit"
    systemctl daemon-reload
    systemctl start "$unit" || die "cannot mount image, inspect systemctl status $unit"
elif [[ ${1:-} != clean ]]; then
    die 'expected install or clean'
fi
dev=$(findmnt -rn -M "$volume" -o SOURCE) || die 'volume not mounted'
[[ $dev == /dev/loop* && $(losetup --raw -n -O BACK-FILE "$dev") == "$image" ]] || die 'unexpected backing file'
[[ ! -L $volume/work ]] || die 'unexpected work symlink'
mkdir -p "$volume/work"
if [[ $1 == clean ]]; then
    # Called only by systemd before the new JVM starts, on the verified private volume.
    find "$volume/work" -xdev -mindepth 1 -delete
fi
chmod 1777 "$volume/work"
if [[ $1 == install ]]; then
    # Validate the same private mount and dynamic-user access before stopping a running bot.
    systemd-run --quiet --wait --collect -p DynamicUser=yes -p ProtectSystem=strict \
        -p "BindPaths=$volume/work:/run/gluttonywork" -p ReadWritePaths=/run/gluttonywork \
        /usr/bin/mktemp /run/gluttonywork/.probe.XXXXXX
    grep -q '^MemAvailable:' /proc/meminfo || die 'missing kernel memory counters'
fi
