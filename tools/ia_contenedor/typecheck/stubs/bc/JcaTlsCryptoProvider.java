package org.bouncycastle.tls.crypto.impl.jcajce;

import java.security.Provider;
import java.security.SecureRandom;

public class JcaTlsCryptoProvider {
    public JcaTlsCryptoProvider setProvider(Provider provider) { return this; }
    public JcaTlsCrypto create(SecureRandom random) { return new JcaTlsCrypto(); }
}
