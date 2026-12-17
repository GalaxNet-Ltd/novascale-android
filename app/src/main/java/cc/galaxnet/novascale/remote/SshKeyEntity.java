// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

/** Metadata and authenticated ciphertext only. The wrapping key stays in Android Keystore. */
@Entity(tableName = "ssh_keys", indices = @Index(value = "publicKey", unique = true))
public final class SshKeyEntity {
    @PrimaryKey @NonNull public final String id;
    @NonNull public final String label;
    @NonNull public final String algorithm;
    @NonNull public final String publicKey;
    @NonNull public final String fingerprint;
    public final long createdAt;
    @NonNull public final String state;
    public final byte[] iv;
    public final byte[] ciphertext;

    public SshKeyEntity(@NonNull String id, @NonNull String label, @NonNull String algorithm,
            @NonNull String publicKey, @NonNull String fingerprint, long createdAt,
            @NonNull String state, byte[] iv, byte[] ciphertext) {
        this.id = id;
        this.label = label;
        this.algorithm = algorithm;
        this.publicKey = publicKey;
        this.fingerprint = fingerprint;
        this.createdAt = createdAt;
        this.state = state;
        this.iv = iv;
        this.ciphertext = ciphertext;
    }
}
