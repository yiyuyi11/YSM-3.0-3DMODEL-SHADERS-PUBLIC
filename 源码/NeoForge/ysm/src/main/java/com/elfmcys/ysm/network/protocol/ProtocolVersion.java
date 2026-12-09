package com.elfmcys.ysm.network.protocol;

/** Exact version and feature requirements for the current unstable protocol. */
public final class ProtocolVersion {
    public static final String CHANNEL_PATH = "protocol";
    // Upstream 0.5.0 wire plus the fork's messages; distinct from v18's 0.5.1-unstable so a v18 peer is refused.
    // pelica.3: upstream 1de3ddf8 changed the 0.5.0 wire (ids 38-40, id 20 removed) without a version bump.
    public static final String CURRENT = "0.5.0-unstable-pelica.3";
    public static final String TRANSPORT_VERSION = CURRENT;

    private ProtocolVersion() {}
}
