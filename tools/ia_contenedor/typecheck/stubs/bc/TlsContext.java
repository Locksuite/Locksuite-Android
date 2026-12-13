package org.bouncycastle.tls;

public interface TlsContext {
    byte[] exportKeyingMaterial(String asciiLabel, byte[] contextValue, int length);
}
