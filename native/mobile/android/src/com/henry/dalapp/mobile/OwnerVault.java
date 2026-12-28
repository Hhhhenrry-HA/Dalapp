package com.henry.dalapp.mobile;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** One app/Android-user key handle. This envelope is not a portable backup. */
final class OwnerVault {
    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "dalapp.mobile.owner.wrap.v1";
    private static final String TRANSFORM = "AES/GCM/NoPadding";
    private static final int VERSION = 1, IV_BYTES = 12, OWNER_BYTES = 32, TAG_BYTES = 16;

    private final File base;
    private final File record;

    OwnerVault(File base) {
        this.base = base;
        this.record = new File(base, "owner.v1");
    }

    private static KeyStore store() throws GeneralSecurityException, IOException {
        KeyStore keys = KeyStore.getInstance(STORE);
        keys.load(null);
        return keys;
    }

    private static BasicFileAttributes attributes(File file) throws IOException {
        return Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    static boolean absent(File file) throws IOException {
        try {
            attributes(file);
            return false;
        } catch (NoSuchFileException e) {
            return true;
        }
    }

    static void requireDirectory(File file) throws IOException {
        if (!attributes(file).isDirectory()) throw new IOException("not_directory");
    }

    byte[] create() throws GeneralSecurityException, IOException {
        KeyStore keys = store();
        // mkdir reserves first creation atomically, including against accidental other-process startup.
        // Any partial creation stays reserved for inspection; there is no reset in this API.
        if (keys.containsAlias(ALIAS) || !base.mkdir()) throw new IOException("already_initialized");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build());
        Cipher cipher = Cipher.getInstance(TRANSFORM);
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey());
        byte[] iv = cipher.getIV();
        if (iv == null || iv.length != IV_BYTES) throw new GeneralSecurityException("wrap_iv");
        byte[] owner = new byte[OWNER_BYTES];
        new SecureRandom().nextBytes(owner);
        boolean keep = false;
        try {
            byte[] encrypted = cipher.doFinal(owner);
            if (encrypted.length != OWNER_BYTES + TAG_BYTES) throw new GeneralSecurityException("wrap_size");
            AtomicFile file = new AtomicFile(record);
            FileOutputStream out = file.startWrite();
            boolean finished = false;
            try {
                out.write(VERSION);
                out.write(iv);
                out.write(encrypted);
                out.getFD().sync();
                file.finishWrite(out);
                finished = true;
            } finally {
                if (!finished) file.failWrite(out);
            }
            if (!attributes(record).isRegularFile()) throw new IOException("owner_unpublished");
            keep = true;
            return owner;
        } finally {
            if (!keep) Arrays.fill(owner, (byte) 0);
        }
    }

    byte[] open() throws GeneralSecurityException, IOException {
        requireDirectory(base);
        BasicFileAttributes attrs = attributes(record);
        if (!attrs.isRegularFile() || attrs.size() != 1 + IV_BYTES + OWNER_BYTES + TAG_BYTES) {
            throw new IOException("owner_format");
        }
        Key key = store().getKey(ALIAS, null);
        if (!(key instanceof SecretKey)) throw new GeneralSecurityException("owner_key_missing");
        byte[] iv = new byte[IV_BYTES];
        byte[] encrypted = new byte[OWNER_BYTES + TAG_BYTES];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(record.toPath()))) {
            if (in.readUnsignedByte() != VERSION) throw new IOException("owner_format");
            in.readFully(iv);
            in.readFully(encrypted);
            if (in.read() != -1) throw new IOException("owner_format");
        }
        Cipher cipher = Cipher.getInstance(TRANSFORM);
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, iv));
        byte[] owner = cipher.doFinal(encrypted);
        if (owner.length == OWNER_BYTES) return owner;
        Arrays.fill(owner, (byte) 0);
        throw new GeneralSecurityException("owner_size");
    }
}
