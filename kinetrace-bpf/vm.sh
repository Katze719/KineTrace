#!/usr/bin/env bash
# Disposable, diskless Fedora/KVM lab. Only the test fixture and program go into the guest.
set -euo pipefail
cd "$(dirname "$0")/.."
cargo build --release --features bpf
kernel=${KERNEL:-/boot/vmlinuz-$(uname -r)}
work=$(mktemp -d)
trap 'find "$work" -depth -delete' EXIT
root="$work/root"
mkdir -p "$root"/{dev,proc,sys,tmp,bin,etc,lib64}
tools=(/usr/bin/{bash,mount,cat,ffprobe,ffmpeg,cmp} target/release/kinetrace)
cp -L "${tools[@]}" "$root/bin/"
ldd "${tools[@]}" | awk '/=> \//{print $3} /^\s*\/.*ld-linux/{print $1}' | sort -u |
while read -r lib; do cp -L "$lib" "$root/lib64/"; done
cp demo/car.mp4 demo/taps.json "$root/"
cat > "$root/init" <<'GUEST'
#!/bin/bash
export PATH=/bin LD_LIBRARY_PATH=/lib64:/usr/lib64
mount -t proc proc /proc
mount -t sysfs sys /sys
mount -t devtmpfs dev /dev
mount -t tracefs tracefs /sys/kernel/tracing
exec </dev/console >/dev/console 2>&1
trap 'echo o >/proc/sysrq-trigger; while :; do :; done' EXIT
set -e
for n in 1 2; do
    kinetrace replay car.mp4 taps.json "track$n" --workers "$n" --trace "frames$n" --bpf "events$n"
    echo "KT frames $n"
    cat "frames$n"
    echo "KT events $n"
    cat "events$n"
    echo "KT done $n"
done
cmp track1 track2
echo 'KT matched'
GUEST
chmod +x "$root/init"
(cd "$root"; find . -print0 | cpio --null -o -H newc --quiet) > "$work/lab.cpio"
mkdir -p demo/vm
timeout 180 qemu-system-x86_64 -enable-kvm -cpu host -smp 2 -m 1536 -nographic \
    -no-reboot -nodefaults -serial stdio -nic none -kernel "$kernel" \
    -initrd "$work/lab.cpio" -append 'console=ttyS0 quiet panic=1' > demo/vm/guest.log
tr -d '\r' < demo/vm/guest.log | awk '
/^KT done/ { out=""; next }
/^KT (events|frames)/ { out="demo/vm/" $2 $3 ".csv"; next }
out { print > out }'
grep -E 'kt_step|^frames=|KT matched' demo/vm/guest.log
grep -q 'KT matched' demo/vm/guest.log
