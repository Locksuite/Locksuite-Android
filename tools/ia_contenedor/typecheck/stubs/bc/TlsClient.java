package org.bouncycastle.tls;

import java.io.IOException;

public interface TlsClient {
    ProtocolVersion[] getProtocolVersions();
    int[] getCipherSuites();
    TlsAuthentication getAuthentication() throws IOException;
    void notifyHandshakeComplete() throws IOException;
}
