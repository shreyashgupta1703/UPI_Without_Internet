package com.demo.upimesh.crypto;

/** Key material from configuration (environment variables). Static: never changes while the process runs. */
public final class EnvKeyMaterialSource implements KeyMaterialSource {

    private final KeyMaterial material;

    public EnvKeyMaterialSource(String keyId, String privateKeyBase64, String retiredKeysSpec) {
        this.material = new KeyMaterial(keyId, privateKeyBase64, retiredKeysSpec);
    }

    @Override public KeyMaterial load() { return material; }
    @Override public String name() { return "env"; }
}
