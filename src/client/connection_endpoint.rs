use hbb_common::Stream;
use std::net::SocketAddr;

fn label(direct: bool, addr: Option<SocketAddr>) -> String {
    let route = if direct { "p2p" } else { "relay" };
    format!(
        "{route}: {}",
        addr.map(|addr| addr.to_string())
            .unwrap_or_else(|| "-".to_owned())
    )
}

pub(crate) async fn connection_endpoint(
    peer: &Stream,
    kcp_peer: Option<SocketAddr>,
    direct: bool,
) -> String {
    let addr = if let Some(addr) = kcp_peer {
        Some(addr)
    } else {
        match peer {
            Stream::Tcp(stream) => stream.0.get_ref().0.as_ref().peer_addr(),
            // Outgoing WebSocket streams store the peer address under local_addr().
            Stream::WebSocket(stream) => Some(stream.local_addr()),
            Stream::WebRTC(stream) => {
                let direct = !stream.is_relayed().await.unwrap_or(true);
                let endpoint = label(direct, stream.remote_addr().await);
                return if direct {
                    endpoint
                } else {
                    format!("{endpoint} (TURN/ICE)")
                };
            }
        }
    };
    label(direct, addr)
}

#[cfg(test)]
mod tests {
    use super::*;
    use hbb_common::tokio::{self, net::TcpStream};

    #[tokio::test]
    async fn reports_actual_tcp_peer_for_p2p_and_relay() {
        let listener = hbb_common::tokio::net::TcpListener::bind("127.0.0.1:0")
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();
        let stream = TcpStream::connect(addr).await.unwrap();
        let local = stream.local_addr().unwrap();
        let peer = Stream::from(stream, local);
        assert_eq!(
            connection_endpoint(&peer, None, true).await,
            format!("p2p: {addr}")
        );
        assert_eq!(
            connection_endpoint(&peer, None, false).await,
            format!("relay: {addr}")
        );
        assert_ne!(addr, local);
    }

    #[test]
    fn formats_ipv6_and_unknown_endpoint() {
        assert_eq!(
            label(true, Some("[::1]:21117".parse().unwrap())),
            "p2p: [::1]:21117"
        );
        assert_eq!(label(false, None), "relay: -");
    }
}
