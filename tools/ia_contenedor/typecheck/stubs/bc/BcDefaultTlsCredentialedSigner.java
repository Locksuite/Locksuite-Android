package org.bouncycastle.tls.crypto.impl.bc;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.tls.Certificate;
import org.bouncycastle.tls.DefaultTlsCredentialedSigner;
import org.bouncycastle.tls.SignatureAndHashAlgorithm;
import org.bouncycastle.tls.crypto.TlsCryptoParameters;

public class BcDefaultTlsCredentialedSigner extends DefaultTlsCredentialedSigner {
    public BcDefaultTlsCredentialedSigner(
        TlsCryptoParameters cryptoParams,
        BcTlsCrypto crypto,
        AsymmetricKeyParameter privateKey,
        Certificate certificate,
        SignatureAndHashAlgorithm signatureAndHashAlgorithm
    ) {}
}
