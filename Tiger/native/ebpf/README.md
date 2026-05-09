# Tiger eBPF Traffic Monitor

Per-UID traffic monitoring using eBPF cgroup socket hooks.

## Overview

`traffic_monitor.c` implements a BPF program that attaches to cgroup egress/ingress
hooks to collect per-UID traffic statistics:

- **Bytes TX/RX** — Total bytes sent and received
- **Packets TX/RX** — Total packet count
- **Connections** — TCP connection count (SYN tracking)
- **Destinations** — Top 100 destination IPs with byte/connection counts

## Build

```bash
# Requires clang with BPF target support
make

# For x86_64 testing
make ARCH=x86_64
```

## Deploy

```bash
# Push to device
make install

# Or manually:
adb push build/traffic_monitor.o /data/adb/tiger/ebpf/
```

## Usage (via tigerd)

Loading and attaching is handled by `EbpfHandler.kt` in the tigerd daemon.
The handler uses `bpftool` commands:

```bash
# Load program
bpftool prog load traffic_monitor.o /sys/fs/bpf/tiger_traffic_{uid} \
  map name tiger_stats_map pinmaps /sys/fs/bpf/tiger_stats_{uid}

# Attach to cgroup
bpftool cgroup attach /sys/fs/cgroup egress pinned /sys/fs/bpf/tiger_traffic_{uid}
bpftool cgroup attach /sys/fs/cgroup ingress pinned /sys/fs/bpf/tiger_traffic_{uid}

# Set target UID in map
bpftool map update pinned /sys/fs/bpf/tiger_stats_{uid}/tiger_uid_map \
  key 0 0 0 0 value <uid_bytes_le>

# Read stats
bpftool map dump pinned /sys/fs/bpf/tiger_stats_{uid}/tiger_stats_map -j
```

## Requirements

- Android kernel 5.4+ with BPF support enabled
- `CONFIG_BPF=y`, `CONFIG_BPF_SYSCALL=y`, `CONFIG_CGROUP_BPF=y`
- `bpftool` binary available on device
