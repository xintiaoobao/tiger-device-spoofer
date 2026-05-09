// SPDX-License-Identifier: GPL-2.0
/**
 * traffic_monitor.c — eBPF program for per-UID traffic statistics.
 *
 * Attaches to cgroup egress/ingress hooks to track:
 * - Bytes sent/received
 * - Packet count (tx/rx)
 * - TCP connection count
 * - Destination IP address distribution (top N)
 *
 * Compile:
 *   clang -target bpf -O2 -g -c traffic_monitor.c -o traffic_monitor.o
 *
 * Load:
 *   bpftool prog load traffic_monitor.o /sys/fs/bpf/tiger_traffic_{uid} \
 *     map name tiger_stats_map pinmaps /sys/fs/bpf/tiger_stats_{uid}
 *
 * Attach:
 *   bpftool cgroup attach /sys/fs/cgroup egress pinned /sys/fs/bpf/tiger_traffic_{uid}
 *   bpftool cgroup attach /sys/fs/cgroup ingress pinned /sys/fs/bpf/tiger_traffic_{uid}
 *
 * Requirements: 7.7
 */

#include <linux/bpf.h>
#include <linux/if_ether.h>
#include <linux/ip.h>
#include <linux/ipv6.h>
#include <linux/tcp.h>
#include <linux/udp.h>
#include <linux/in.h>
#include <bpf/bpf_helpers.h>
#include <bpf/bpf_endian.h>

/* ========================================================================
 * Constants
 * ======================================================================== */

#define MAX_DESTINATIONS    100
#define STATS_KEY_BYTES_TX  0
#define STATS_KEY_BYTES_RX  1
#define STATS_KEY_PKTS_TX   2
#define STATS_KEY_PKTS_RX   3
#define STATS_KEY_CONNS     4

/* ========================================================================
 * Data structures
 * ======================================================================== */

/* Key for the destination stats map */
struct dest_key {
    __u32 ip;       /* Destination IPv4 address (network byte order) */
    __u16 port;     /* Destination port (host byte order) */
    __u16 pad;      /* Padding for alignment */
};

/* Value for the destination stats map */
struct dest_value {
    __u64 bytes;            /* Total bytes to this destination */
    __u32 connection_count; /* Number of connections */
    __u32 pad;              /* Padding */
};

/* ========================================================================
 * BPF Maps
 * ======================================================================== */

/**
 * tiger_uid_map — Stores the target UID to monitor.
 * Key: 0 (single entry)
 * Value: UID (u32)
 */
struct {
    __uint(type, BPF_MAP_TYPE_ARRAY);
    __uint(max_entries, 1);
    __type(key, __u32);
    __type(value, __u32);
} tiger_uid_map SEC(".maps");

/**
 * tiger_stats_map — Aggregate traffic statistics.
 * Key: stat type (0=bytes_tx, 1=bytes_rx, 2=pkts_tx, 3=pkts_rx, 4=conns)
 * Value: counter (u64)
 */
struct {
    __uint(type, BPF_MAP_TYPE_ARRAY);
    __uint(max_entries, 8);
    __type(key, __u32);
    __type(value, __u64);
} tiger_stats_map SEC(".maps");

/**
 * tiger_dest_map — Per-destination traffic statistics.
 * Key: dest_key (IP + port)
 * Value: dest_value (bytes + connection count)
 */
struct {
    __uint(type, BPF_MAP_TYPE_LRU_HASH);
    __uint(max_entries, MAX_DESTINATIONS);
    __type(key, struct dest_key);
    __type(value, struct dest_value);
} tiger_dest_map SEC(".maps");

/**
 * tiger_conn_track — Tracks active TCP connections (SYN seen).
 * Key: dest_key (IP + port)
 * Value: 1 if connection counted
 */
struct {
    __uint(type, BPF_MAP_TYPE_LRU_HASH);
    __uint(max_entries, 1024);
    __type(key, struct dest_key);
    __type(value, __u32);
} tiger_conn_track SEC(".maps");

/* ========================================================================
 * Helper functions
 * ======================================================================== */

/**
 * Check if the packet belongs to the target UID.
 * Returns 1 if the UID matches, 0 otherwise.
 */
static __always_inline int check_uid(struct __sk_buff *skb)
{
    __u32 key = 0;
    __u32 *target_uid;
    __u32 sock_uid;

    target_uid = bpf_map_lookup_elem(&tiger_uid_map, &key);
    if (!target_uid)
        return 0;

    /* bpf_get_socket_uid returns the UID of the socket owner */
    sock_uid = bpf_get_socket_uid(skb);

    return (sock_uid == *target_uid) ? 1 : 0;
}

/**
 * Increment a stats counter atomically.
 */
static __always_inline void inc_stat(__u32 stat_key, __u64 value)
{
    __u64 *counter;

    counter = bpf_map_lookup_elem(&tiger_stats_map, &stat_key);
    if (counter)
        __sync_fetch_and_add(counter, value);
}

/**
 * Update destination statistics.
 */
static __always_inline void update_dest_stats(__u32 dst_ip, __u16 dst_port, __u32 pkt_len)
{
    struct dest_key dkey = {};
    struct dest_value *dval;
    struct dest_value new_val = {};

    dkey.ip = dst_ip;
    dkey.port = dst_port;
    dkey.pad = 0;

    dval = bpf_map_lookup_elem(&tiger_dest_map, &dkey);
    if (dval) {
        __sync_fetch_and_add(&dval->bytes, pkt_len);
    } else {
        new_val.bytes = pkt_len;
        new_val.connection_count = 0;
        bpf_map_update_elem(&tiger_dest_map, &dkey, &new_val, BPF_NOEXIST);
    }
}

/**
 * Track new TCP connections (SYN packets).
 */
static __always_inline void track_connection(__u32 dst_ip, __u16 dst_port, __u8 tcp_flags)
{
    /* Only count SYN (without ACK) as new connection */
    if ((tcp_flags & 0x02) && !(tcp_flags & 0x10)) {
        struct dest_key ckey = {};
        __u32 one = 1;

        ckey.ip = dst_ip;
        ckey.port = dst_port;
        ckey.pad = 0;

        /* Check if we already counted this connection */
        if (!bpf_map_lookup_elem(&tiger_conn_track, &ckey)) {
            bpf_map_update_elem(&tiger_conn_track, &ckey, &one, BPF_NOEXIST);

            /* Increment global connection counter */
            inc_stat(STATS_KEY_CONNS, 1);

            /* Increment per-destination connection counter */
            struct dest_value *dval = bpf_map_lookup_elem(&tiger_dest_map, &ckey);
            if (dval) {
                __sync_fetch_and_add(&dval->connection_count, 1);
            }
        }
    }
}

/* ========================================================================
 * BPF Programs — Cgroup socket hooks
 * ======================================================================== */

/**
 * Egress (outgoing) traffic monitor.
 * Attached to cgroup egress — counts bytes/packets sent by the target UID.
 */
SEC("cgroup_skb/egress")
int tiger_egress(struct __sk_buff *skb)
{
    __u32 pkt_len;
    void *data;
    void *data_end;
    struct iphdr *iph;
    __u32 dst_ip = 0;
    __u16 dst_port = 0;

    /* Check if this packet belongs to our target UID */
    if (!check_uid(skb))
        return 1; /* Allow packet, not our target */

    pkt_len = skb->len;

    /* Increment TX counters */
    inc_stat(STATS_KEY_BYTES_TX, pkt_len);
    inc_stat(STATS_KEY_PKTS_TX, 1);

    /* Parse IP header for destination info */
    data = (void *)(long)skb->data;
    data_end = (void *)(long)skb->data_end;

    /* Bounds check for IPv4 header */
    if (data + sizeof(struct iphdr) > data_end)
        return 1;

    iph = data;

    /* Only handle IPv4 for destination tracking */
    if (iph->version == 4) {
        dst_ip = iph->daddr;

        /* Parse transport layer for port */
        __u32 ip_hdr_len = iph->ihl * 4;
        void *transport = data + ip_hdr_len;

        if (iph->protocol == IPPROTO_TCP) {
            struct tcphdr *tcph = transport;
            if ((void *)(tcph + 1) <= data_end) {
                dst_port = bpf_ntohs(tcph->dest);
                /* Track TCP connections via SYN flag */
                __u8 flags = (((__u8 *)tcph)[13]);
                track_connection(dst_ip, dst_port, flags);
            }
        } else if (iph->protocol == IPPROTO_UDP) {
            struct udphdr *udph = transport;
            if ((void *)(udph + 1) <= data_end) {
                dst_port = bpf_ntohs(udph->dest);
            }
        }

        /* Update per-destination stats */
        if (dst_ip != 0) {
            update_dest_stats(dst_ip, dst_port, pkt_len);
        }
    }

    return 1; /* Always allow — we're monitoring, not filtering */
}

/**
 * Ingress (incoming) traffic monitor.
 * Attached to cgroup ingress — counts bytes/packets received by the target UID.
 */
SEC("cgroup_skb/ingress")
int tiger_ingress(struct __sk_buff *skb)
{
    __u32 pkt_len;

    /* Check if this packet belongs to our target UID */
    if (!check_uid(skb))
        return 1; /* Allow packet, not our target */

    pkt_len = skb->len;

    /* Increment RX counters */
    inc_stat(STATS_KEY_BYTES_RX, pkt_len);
    inc_stat(STATS_KEY_PKTS_RX, 1);

    return 1; /* Always allow — monitoring only */
}

/* License declaration required for BPF programs */
char _license[] SEC("license") = "GPL";
