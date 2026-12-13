package org.bouncycastle.cert.jcajce;

import org.bouncycastle.cert.X509CertificateHolder;
import java.security.Provider;
import java.security.cert.X509Certificate;

public class JcaX509CertificateConverter {
    public JcaX509CertificateConverter setProvider(Provider provider) { return this; }
    public X509Certificate getCertificate(X509CertificateHolder holder) { return null; }
}
