package org.bouncycastle.tls;

public final class ProtocolVersion {
    public static final ProtocolVersion TLSv13 = new ProtocolVersion();
    public ProtocolVersion[] only() { return new ProtocolVersion[] { this }; }
}
