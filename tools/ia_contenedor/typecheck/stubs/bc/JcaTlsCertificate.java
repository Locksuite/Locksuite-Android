package org.bouncycastle.tls.crypto.impl.jcajce;

import org.bouncycastle.tls.crypto.TlsCertificate;
import java.security.cert.X509Certificate;

public class JcaTlsCertificate implements TlsCertificate {
    public JcaTlsCertificate(JcaTlsCrypto crypto, X509Certificate certificate) {}
}
