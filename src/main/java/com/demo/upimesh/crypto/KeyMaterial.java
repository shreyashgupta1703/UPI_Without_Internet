package com.demo.upimesh.crypto;

/**
 * What a key source hands to KeyRing: the current key id, the current private key (base64 PKCS#8) and the retired
 * keys that may still decrypt in-flight packets ("kid:base64,kid2:base64").
 *
 * This record carries a SECRET, so toString() is overridden: the default record toString would print every field
 * into any log line or exception message that mentions the object.
 */
public record KeyMaterial(String currentKeyId, String currentPrivateKeyBase64, String retiredKeysSpec) {
    @Override
    public String toString() {
        return "KeyMaterial[currentKeyId=" + currentKeyId + ", privateKey=***, retiredKeys=***]";
    }
}
