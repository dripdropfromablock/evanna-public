use crate::actor::server_actor::ServerMessage;
use crate::message::{Message, MessageHandler};
use crate::peer::Peer;
use std::sync::mpsc::Sender;
pub struct ConnectToPeerHandler;

impl MessageHandler<ServerMessage> for ConnectToPeerHandler {
    fn get_code(&self) -> u32 {
        18
    }
    fn handle(&self, message: &mut Message, sender: Sender<ServerMessage>) {
        let Some(peer) = Peer::new_from_message(message) else {
            return;
        };
        #[cfg(target_os = "android")]
        if matches!(peer.connection_type, crate::peer::ConnectionType::P) {
            crate::message::search_probe::BROKERED_CONTROL_REQUESTS
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
        let _ = sender.send(ServerMessage::ConnectToPeer(peer));
    }
}
