package com.henry.dalapp.mobile;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Revision-selected AES-GCM records per service under the no-backup data root, wrapped by an
 * app-only AndroidKeyStore key, like the owner record. The service id is the
 * associated data, so a record cannot be moved to another service.
 */
final class ConnectionVault implements ServiceConnections.Editable {
    private static final String STORE = "AndroidKeyStore";
    private static final String DEFAULT_ALIAS = "dalapp.mobile.connections.v1";
    private static final String TRANSFORM = "AES/GCM/NoPadding";
    private static final int VERSION = 1, IV_BYTES = 12, TAG_BYTES = 16, LIMIT = 1 << 20;

    private final File directory;
    private final String alias;

    ConnectionVault(File base) { this(base, "connections", DEFAULT_ALIAS); }

    ConnectionVault(File base, String subdir, String alias) {
        this.directory = new File(base, subdir);
        this.alias = alias;
    }

    private File record(byte[] service) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(service);
        StringBuilder name = new StringBuilder(64);
        for (byte b : digest) name.append(String.format("%02x", b & 0xff));
        return new File(directory, name.toString());
    }

    private SecretKey key(boolean create) throws GeneralSecurityException, IOException {
        KeyStore keys = KeyStore.getInstance(STORE);
        keys.load(null);
        Key key = keys.getKey(alias, null);
        if (key instanceof SecretKey) return (SecretKey) key;
        if (!create) return null;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    @Override public byte[] load(byte[] service) {
        try {
            File file = record(service);
            if (OwnerVault.absent(file)) return null;
            if (file.length() > LIMIT + 1 + IV_BYTES + TAG_BYTES) return new byte[0];
            byte[] sealed = Files.readAllBytes(file.toPath());
            SecretKey key = key(false);
            if (key == null || sealed.length < 1 + IV_BYTES + TAG_BYTES || sealed[0] != VERSION) return new byte[0];
            Cipher cipher = Cipher.getInstance(TRANSFORM);
            cipher.init(Cipher.DECRYPT_MODE, key,
                    new GCMParameterSpec(TAG_BYTES * 8, Arrays.copyOfRange(sealed, 1, 1 + IV_BYTES)));
            cipher.updateAAD(service);
            return cipher.doFinal(sealed, 1 + IV_BYTES, sealed.length - 1 - IV_BYTES);
        } catch (GeneralSecurityException e) {
            return new byte[0];
        } catch (IOException e) {
            throw new IllegalStateException("storage");
        }
    }

    @Override public void save(byte[] service, byte[] connection) throws GeneralSecurityException, IOException {
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException("connections_dir");
        Cipher cipher = Cipher.getInstance(TRANSFORM);
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        cipher.updateAAD(service);
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_BYTES) throw new GeneralSecurityException("wrap_iv");
        byte[] encrypted;
        try {
            encrypted = cipher.doFinal(connection);
        } finally {
            Arrays.fill(connection, (byte) 0);
        }
        AtomicFile file = new AtomicFile(record(service));
        FileOutputStream out = file.startWrite();
        boolean finished = false;
        try {
            byte[] sealed = ByteBuffer.allocate(1 + IV_BYTES + encrypted.length)
                    .put((byte) VERSION).put(iv).put(encrypted).array();
            out.write(sealed);
            out.getFD().sync();
            file.finishWrite(out);
            finished = true;
            if (!Arrays.equals(sealed, Files.readAllBytes(record(service).toPath()))) {
                throw new IOException("connection_write");
            }
        } finally {
            if (!finished) file.failWrite(out);
        }
    }

    void discard(byte[] slot) throws GeneralSecurityException, IOException {
        File file = record(slot);
        new AtomicFile(file).delete();
        if (!OwnerVault.absent(file)) throw new IOException("connection_cleanup");
    }

    @Override public void forgetBoth(String service) throws GeneralSecurityException, IOException {
        for (String suffix : new String[]{"", "\0even"}) {
            discard((service + suffix).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }
}
