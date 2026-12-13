package org.bouncycastle.tls;

import org.bouncycastle.tls.crypto.TlsCrypto;
import java.io.IOException;

public abstract class DefaultTlsClient implements TlsClient {
    protected TlsClientContext context;
    public DefaultTlsClient(TlsCrypto crypto) {}
    protected ProtocolVersion[] getSupportedVersions() { return ProtocolVersion.TLSv13.only(); }
    protected int[] getSupportedCipherSuites() { return new int[0]; }
    public ProtocolVersion[] getProtocolVersions() { return getSupportedVersions(); }
    public int[] getCipherSuites() { return getSupportedCipherSuites(); }
    public void notifyHandshakeComplete() throws IOException {}
}
