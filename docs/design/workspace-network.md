# Workspace network: as built

Addendum to [workspaces-for-apps.md](workspaces-for-apps.md) (porthole-o2h.1). It records what the
runtime and the host do, and what is known about their limits.

## Policy

- **Internet only.** The kernel (`net::is_global` in the Appine fork) and the host
  (`WorkspaceNetworkPolicy`) both refuse anything that is not a globally routable unicast address:
  private, loopback, link-local, CGNAT, multicast, documentation and other special ranges, IPv4
  and IPv6, including IPv6 forms that carry an IPv4 address (v4-mapped, NAT64, 6to4). The two tables
  must stay in step; each has a test with the same cases. The host copy matters most, since the
  worker cannot change it. Porthole therefore needs no local-network permission.
- **Off by default.** The switch is saved per workspace (`workspace-network-v1`). The host reads it on
  every request.

## Path of a socket

1. The guest's socket is private (`private_inet`). At its first connect (stream) or first send
   (datagram) to a global address, the kernel asks `WorkspaceNative.Network.dial` on a thread of its
   own, never under the kernel lock. At most 4 dials and 4 DNS queries are in flight per
   machine, and at most 8 DIAL/DNS Binder calls run at once across the Porthole process; excess
   calls answer EAGAIN at once so blackholed dials cannot hold every Binder thread.
2. `NetworkBroker` (host, one per workspace worker) checks the caller's uid, the switch and the
   policy, makes a socket of the address's family with `Os.socket`, binds it to the default
   `Network` (VPN and Private DNS apply), connects a stream with a 15 s timeout, and returns that one
   descriptor. A datagram socket comes back unconnected, so the kernel enforces the range policy on
   every later `sendto`.
3. The kernel makes the descriptor nonblocking and close-on-exec, then replaces the guest socket in
   place (same descriptor number). Everything after is the existing passthrough.
4. DNS: `/etc/resolv.conf` names `127.0.0.53`; the kernel hands queries to `Network.dns`, answered by
   `DnsResolver.rawQuery`. A refusal or timeout answers SERVFAIL at once.

Listening sockets never leave the machine: `bind`/`listen` never dials, and a connect to the guest's
own port stays in process.

## Network off

Saving the switch off comes first, so the host refuses new dials. Then the worker's machine gets
`network_off`: it shuts down every socket the guest moved onto a host descriptor, marks datagram
sockets so they refuse sends (`ENETDOWN`), and drops the answers to dials still in flight. Turning
the switch on again needs nothing: the next dial is allowed.

Why a kernel op rather than a duplicate descriptor kept by the host for `shutdown()`: a host-held
duplicate keeps a TCP socket alive after the guest closes it, so the guest's `close()` would send no
FIN. The cost is a weaker boundary (the op runs inside the worker), which the host's refusal of new
dials backs up.

**UDP `shutdown()` check.** On the emulator (Android 17, kernel 6.12.81-android16, x86_64),
`shutdown(SHUT_RDWR)` on a duplicate of a UDP socket makes the next send fail with `EPIPE`, connected
or not (an unconnected one reports `ENOTCONN` from `shutdown` but still stops sends). Not run on a
phone.

## Worker syscall containment

Before guest code runs, `appine_hal::worker_seccomp` installs a seccomp filter (`TSYNC`) on the
isolated worker. It denies `connect`, `io_uring_setup`, `bind`, `socketpair`,
`socket(AF_PACKET|AF_NETLINK|SOCK_RAW|SOCK_PACKET)`, `sendto` with a destination, `MSG_FASTOPEN`
on `sendto`/`sendmsg`, the privileged options `IP_TRANSPARENT`, `IP_HDRINCL`, `IP_FREEBIND`,
`IPV6_TRANSPARENT`, `IPV6_HDRINCL`, `SO_BINDTODEVICE` and `SO_MARK`, and syscall numbers with the
x32 high bit set or a non-native architecture. This stops a hostile worker from re-aiming the
connected TCP descriptor or the datagram relay descriptor the host handed it.

The filter cannot inspect `msg_name` inside `sendmsg`'s `struct msghdr`. A destination on a
connected TCP or SEQPACKET socket is ignored by Linux; an unconnected UDP socket would need a new
socket, which Android's SELinux forbids for an `isolatedProcess` worker:
`system/sepolicy/private/isolated_app.te` only allows `{ tcp_socket udp_socket }` descriptors
received over IPC (`rw_socket_perms_no_ioctl`) and states "New socket creation is not permitted",
and `system/sepolicy/private/app_neverallows.te` neverallows `netlink_socket`/`packet_socket`
and the other untrusted-app socket classes. `system/sepolicy/private/app.te` also neverallows
capabilities for `appdomain` (except bluetooth/network_stack), so the privileged `setsockopt`
options and raw sockets fail the kernel capability check even before seccomp. These SELinux and
capability checks are defence in depth; the seccomp filter denies the same syscalls so a policy
relaxation does not open the re-aiming path.

## Known limits

- Socket options set before the move are lost, except the two timeouts; after it only `TCP_NODELAY`
  and the timeouts are accepted.
- A second `connect` on a moved datagram socket returns `EISCONN`.
- DNS over TCP to the stub is refused; answers longer than 512 bytes are not truncated.
- An IPv6 datagram socket sending to a v4-mapped address gets an IPv4 host socket: untested.
- Emulator networks have no IPv6 route, so resolvers that try IPv6 first (busybox `wget`, and
  `apk` on its first fetch in a workspace) fail there; that is the emulator, not the broker.
