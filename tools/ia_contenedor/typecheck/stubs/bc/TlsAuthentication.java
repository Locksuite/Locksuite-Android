package org.bouncycastle.tls;

import java.io.IOException;

public interface TlsAuthentication {
    void notifyServerCertificate(TlsServerCertificate serverCertificate) throws IOException;
    TlsCredentials getClientCredentials(CertificateRequest certificateRequest) throws IOException;
}
