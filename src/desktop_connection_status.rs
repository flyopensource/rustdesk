use serde_json::{json, Value};
use std::{collections::BTreeMap, net::SocketAddr, sync::Mutex};

lazy_static::lazy_static! {
    static ref CONNECTIONS: Mutex<BTreeMap<String, Value>> = Default::default();
}

pub(crate) struct ConnectionStatus {
    host: String,
    transport: &'static str,
    local_addr: Option<SocketAddr>,
}

impl ConnectionStatus {
    pub(crate) fn new(host: &str, transport: &'static str, local_addr: Option<SocketAddr>) -> Self {
        Self {
            host: host.to_owned(),
            transport,
            local_addr,
        }
    }

    pub(crate) fn connected(&self) {
        CONNECTIONS.lock().unwrap().insert(
            self.host.clone(),
            json!({
                "id_server": self.host,
                "transport": self.transport,
                "local_port": self.local_addr.map(|addr| addr.port()),
            }),
        );
    }

    pub(crate) fn disconnected(&self) {
        CONNECTIONS.lock().unwrap().remove(&self.host);
    }

    pub(crate) fn set_local_addr(&mut self, local_addr: Option<SocketAddr>) {
        self.disconnected();
        self.local_addr = local_addr;
    }
}

impl Drop for ConnectionStatus {
    fn drop(&mut self) {
        self.disconnected();
    }
}

pub(crate) fn snapshot() -> Value {
    json!(CONNECTIONS.lock().unwrap().values().collect::<Vec<_>>())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reports_connected_socket_and_clears_on_disconnect_and_exit() {
        let connection = ConnectionStatus::new(
            "status-test.example:21116",
            "TCP",
            Some("127.0.0.1:34567".parse().unwrap()),
        );
        connection.connected();
        let expected = json!({"id_server": "status-test.example:21116", "transport": "TCP", "local_port": 34567});
        assert!(snapshot().as_array().unwrap().contains(&expected));
        connection.disconnected();
        assert!(!snapshot().as_array().unwrap().contains(&expected));
        connection.connected();
        drop(connection);
        assert!(!snapshot().as_array().unwrap().contains(&expected));
    }

    #[test]
    fn rebind_reports_new_port_only_after_response() {
        let mut connection = ConnectionStatus::new(
            "rebind-test.example:21116",
            "UDP",
            Some("0.0.0.0:34568".parse().unwrap()),
        );
        connection.connected();
        connection.set_local_addr(Some("0.0.0.0:34569".parse().unwrap()));
        assert!(!snapshot()
            .as_array()
            .unwrap()
            .iter()
            .any(|item| item["id_server"] == "rebind-test.example:21116"));
        connection.connected();
        assert!(snapshot().as_array().unwrap().contains(&json!({"id_server": "rebind-test.example:21116", "transport": "UDP", "local_port": 34569})));
    }
}
