use socket2::{Domain, Protocol, SockAddr, Socket, Type};
use std::io;
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::sync::OnceLock;
use std::time::{Duration, Instant};

static EPOCH: OnceLock<Instant> = OnceLock::new();

#[inline]
pub fn now_ms() -> i64 {
    let start = EPOCH.get_or_init(Instant::now);
    start.elapsed().as_millis() as i64
}

#[inline]
pub fn now_us() -> i64 {
    let start = EPOCH.get_or_init(Instant::now);
    start.elapsed().as_micros() as i64
}

/// Binds a UDP socket tagged with `IP_TOS = 0xB8` (DSCP EF / WMM Voice) and `SO_REUSEADDR`.
/// Uses `socket2` with zero `unsafe` code.
pub fn bind_udp_voice(port: u16, rcv_buf_bytes: usize) -> io::Result<UdpSocket> {
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    let _ = sock.set_tos_v4(0xB8);
    let _ = sock.set_recv_buffer_size(rcv_buf_bytes);
    let _ = sock.set_send_buffer_size(32_768);
    sock.set_read_timeout(Some(Duration::from_millis(200)))?;

    #[cfg(unix)]
    let bind_ip = Ipv4Addr::UNSPECIFIED;
    #[cfg(not(unix))]
    let bind_ip = Ipv4Addr::LOCALHOST;

    sock.bind(&SockAddr::from(SocketAddrV4::new(bind_ip, port)))?;
    Ok(UdpSocket::from(sock))
}

/// Raises the current audio thread priority via `thread-priority` with zero `unsafe` code.
pub fn boost_audio_thread_priority() {
    let _ = thread_priority::set_current_thread_priority(thread_priority::ThreadPriority::Max);
}
