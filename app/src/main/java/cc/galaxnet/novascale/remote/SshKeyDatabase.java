// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote;

import androidx.room.Database;
import androidx.room.RoomDatabase;

@Database(entities = SshKeyEntity.class, version = 1, exportSchema = true)
public abstract class SshKeyDatabase extends RoomDatabase {
    public abstract SshKeyDao keys();
}
