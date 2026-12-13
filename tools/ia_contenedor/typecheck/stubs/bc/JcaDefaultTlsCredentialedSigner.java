package org.bouncycastle.tls.crypto.impl.jcajce;

import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.DefaultTlsCredentialedSigner;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;
import java.security.PrivateKey;

public class JcaDefaultTlsCredentialedSigner extends DefaultTlsCredentialedSigner {
    public JcaDefaultTlsCredentialedSigner(
        TlsCryptoParameters cryptoParams,
        JcaTlsCrypto crypto,
        PrivateKey privateKey,
        Certificate certificate,
        SignatureAndHashAlgorithm signatureAndHashAlgorithm
    ) {}
}
