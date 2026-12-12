/// Packet identifiers and login-state transitions used by the Rust proxy.
///
/// Keep these protocol-specific values in one place instead of scattering
/// numeric packet IDs and version thresholds through the socket loops.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct ProtocolStateProfile {
    pub has_configuration_state: bool,
    pub login_set_compression_packet_id: i32,
    pub login_success_packet_id: i32,
    pub configuration_finish_packet_id: i32,
    pub configuration_finish_ack_packet_id: i32,
}

impl ProtocolStateProfile {
    /// Minecraft 1.20.2 (protocol 764) introduced the Configuration phase.
    pub fn for_version(protocol_version: i32) -> Self {
        Self {
            has_configuration_state: protocol_version >= 764,
            login_set_compression_packet_id: 0x03,
            login_success_packet_id: 0x02,
            configuration_finish_packet_id: 0x03,
            configuration_finish_ack_packet_id: 0x03,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn protocol_763_transitions_directly_from_login_to_play() {
        let profile = ProtocolStateProfile::for_version(763);
        assert!(!profile.has_configuration_state);
    }

    #[test]
    fn protocol_764_uses_the_configuration_phase() {
        let profile = ProtocolStateProfile::for_version(764);
        assert!(profile.has_configuration_state);
    }

    #[test]
    fn login_and_configuration_packet_ids_are_named_in_one_profile() {
        let profile = ProtocolStateProfile::for_version(774);
        assert_eq!(profile.login_set_compression_packet_id, 0x03);
        assert_eq!(profile.login_success_packet_id, 0x02);
        assert_eq!(profile.configuration_finish_packet_id, 0x03);
        assert_eq!(profile.configuration_finish_ack_packet_id, 0x03);
    }
}
