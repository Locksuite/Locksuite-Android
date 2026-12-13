package org.bouncycastle.cert.jcajce;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.operator.ContentSigner;
import java.math.BigInteger;
import java.security.PublicKey;
import java.util.Date;

public class JcaX509v3CertificateBuilder {
    public JcaX509v3CertificateBuilder(
        X500Name issuer, BigInteger serial, Date notBefore, Date notAfter, X500Name subject, PublicKey publicKey
    ) {}
    public X509CertificateHolder build(ContentSigner signer) { return null; }
}
