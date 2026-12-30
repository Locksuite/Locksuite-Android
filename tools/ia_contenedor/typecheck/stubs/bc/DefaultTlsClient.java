package org.bouncycastle.tls;

import org.bouncycastle.tls.crypto.TlsCrypto;
import java.io.IOException;
import java.util.Vector;

public abstract class DefaultTlsClient implements TlsClient {
    protected TlsClientContext context;
    public DefaultTlsClient(TlsCrypto crypto) {}
    protected ProtocolVersion[] getSupportedVersions() { return ProtocolVersion.TLSv13.only(); }
    protected int[] getSupportedCipherSuites() { return new int[0]; }
    protected Vector<?> getSupportedGroups(Vector<?> namedGroupRoles) { return new Vector<>(); }
    public CertificateStatusRequest getCertificateStatusRequest() { return null; }
    public ProtocolVersion[] getProtocolVersions() { return getSupportedVersions(); }
    public int[] getCipherSuites() { return getSupportedCipherSuites(); }
    public void notifyHandshakeComplete() throws IOException {}
    public void notifyAlertRaised(short alertLevel, short alertDescription, String message, Throwable cause) {}
    public void notifyAlertReceived(short alertLevel, short alertDescription) {}
}
