package org.bouncycastle.crypto.util;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import java.io.IOException;

public class PrivateKeyFactory {
    public static AsymmetricKeyParameter createKey(byte[] privateKeyInfoData) throws IOException {
        return new AsymmetricKeyParameter();
    }
}
