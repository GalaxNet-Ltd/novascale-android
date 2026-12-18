// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files;

import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Insert;
import androidx.room.PrimaryKey;
import androidx.room.Query;
import androidx.room.RoomDatabase;
import java.util.List;

@Database(entities = {SftpFavoritesDatabase.Folder.class}, version = 1, exportSchema = true)
public abstract class SftpFavoritesDatabase extends RoomDatabase {
    @Entity(tableName = "sftp_folders")
    public static class Folder {
        @PrimaryKey @NonNull public final String id;
        @NonNull public final String profile;
        @NonNull public final String host;
        @NonNull public final byte[] payload;

        public Folder(@NonNull String id, @NonNull String profile, @NonNull String host, @NonNull byte[] payload) {
            this.id = id;
            this.profile = profile;
            this.host = host;
            this.payload = payload;
        }
    }

    @Dao
    public interface Folders {
        @Query("SELECT * FROM sftp_folders ORDER BY rowid DESC") List<Folder> all();
        @Insert void insert(Folder folder);
        @Query("DELETE FROM sftp_folders WHERE id = :id") void remove(String id);
        @Query("DELETE FROM sftp_folders WHERE profile = :profile") void removeProfile(String profile);
        @Query("DELETE FROM sftp_folders WHERE host = :host") void removeHost(String host);
    }

    public abstract Folders folders();
}
