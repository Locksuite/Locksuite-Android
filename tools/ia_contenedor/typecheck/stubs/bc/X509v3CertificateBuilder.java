package org.bouncycastle.cert;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.operator.ContentSigner;
import java.math.BigInteger;
import java.util.Date;
import java.util.Locale;

public class X509v3CertificateBuilder {
    public X509v3CertificateBuilder(
        X500Name issuer,
        BigInteger serial,
        Date notBefore,
        Date notAfter,
        Locale dateLocale,
        X500Name subject,
        SubjectPublicKeyInfo publicKeyInfo
    ) {}
    public X509CertificateHolder build(ContentSigner signer) { return new X509CertificateHolder(); }
}
