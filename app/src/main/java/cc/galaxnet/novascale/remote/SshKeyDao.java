// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;
import java.util.List;

@Dao
public interface SshKeyDao {
    @Query("SELECT * FROM ssh_keys ORDER BY label COLLATE NOCASE, id")
    List<SshKeyEntity> all();

    @Query("SELECT * FROM ssh_keys WHERE id = :id AND state = 'ready'")
    SshKeyEntity find(String id);

    @Query("SELECT * FROM ssh_keys WHERE publicKey = :publicKey AND state = 'ready'")
    SshKeyEntity duplicate(String publicKey);

    @Insert
    void beginCreate(SshKeyEntity key);

    @Query("UPDATE ssh_keys SET state = 'ready', iv = :iv, ciphertext = :ciphertext WHERE id = :id AND state = 'creating'")
    int finishCreate(String id, byte[] iv, byte[] ciphertext);

    @Query("UPDATE ssh_keys SET label = :label WHERE id = :id AND state = 'ready'")
    int rename(String id, String label);

    @Query("UPDATE ssh_keys SET state = 'deleting' WHERE id = :id AND state = 'ready'")
    int beginDelete(String id);

    @Query("DELETE FROM ssh_keys WHERE id = :id AND state IN ('creating', 'deleting')")
    int finishCleanup(String id);
}
