package org.bouncycastle.jce.provider;

import java.security.Provider;

public final class BouncyCastleProvider extends Provider {
    public BouncyCastleProvider() {
        super("BC", "1.80", "stub");
    }
}
