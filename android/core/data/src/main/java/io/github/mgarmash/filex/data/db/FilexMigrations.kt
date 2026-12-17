package io.github.mgarmash.filex.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mgarmash.filex.model.LEGACY_ACCOUNT_ID

object FilexMigrations {
    /** Adds transfer metadata needed to resume downloads safely and retries uploads conditionally. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE transfers ADD COLUMN mime TEXT")
            db.execSQL("ALTER TABLE transfers ADD COLUMN remote_sig TEXT")
            db.execSQL("ALTER TABLE transfers ADD COLUMN expect TEXT")
        }
    }

    /** Rebuilds every account-owned table so v0.1 data becomes owned by the deterministic legacy account. */
    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            val legacy = LEGACY_ACCOUNT_ID.value

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `accounts` (
                    `id` TEXT NOT NULL,
                    `server_url` TEXT NOT NULL,
                    `user_id` INTEGER NOT NULL,
                    `email` TEXT NOT NULL,
                    `username` TEXT NOT NULL,
                    `locale` TEXT,
                    `display_name` TEXT,
                    `server_info_json` TEXT,
                    `server_info_fetched_at` INTEGER,
                    `created_at` INTEGER NOT NULL,
                    `last_used_at` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """,
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_accounts_server_url_user_id` ON `accounts` (`server_url`, `user_id`)")
            db.execSQL(
                """
                INSERT OR IGNORE INTO `accounts`
                    (`id`, `server_url`, `user_id`, `email`, `username`, `locale`, `display_name`,
                     `server_info_json`, `server_info_fetched_at`, `created_at`, `last_used_at`)
                VALUES ('$legacy', '', 0, '', '', NULL, NULL, NULL, NULL, 0, 0)
                """,
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `push_registrations` (
                    `account_id` TEXT NOT NULL,
                    `enabled` INTEGER NOT NULL,
                    `distributor` TEXT,
                    `endpoint_hash` TEXT,
                    `device_id` INTEGER,
                    `registered_at` INTEGER,
                    `reauth_required` INTEGER NOT NULL,
                    `up_instance` TEXT NOT NULL,
                    PRIMARY KEY(`account_id`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )

            db.execSQL("CREATE TABLE `legacy_backup_baseline` AS SELECT * FROM `baseline`")
            db.execSQL("CREATE TABLE `legacy_backup_sync_issues` AS SELECT * FROM `sync_issues`")

            db.execSQL(
                """
                CREATE TABLE `new_remote_entries` (
                    `account_id` TEXT NOT NULL,
                    `path` TEXT NOT NULL,
                    `parent` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `type` TEXT NOT NULL,
                    `size` INTEGER NOT NULL,
                    `last_modified` INTEGER NOT NULL,
                    `node_id` INTEGER NOT NULL,
                    `mime` TEXT,
                    `thumb_url` TEXT,
                    `fetched_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `path`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_remote_entries`
                    (`account_id`, `path`, `parent`, `name`, `type`, `size`, `last_modified`, `node_id`, `mime`, `thumb_url`, `fetched_at`)
                SELECT '$legacy', `path`, `parent`, `name`, `type`, `size`, `last_modified`, `node_id`, `mime`, `thumb_url`, `fetched_at`
                FROM `remote_entries`
                """,
            )
            db.execSQL("DROP TABLE `remote_entries`")
            db.execSQL("ALTER TABLE `new_remote_entries` RENAME TO `remote_entries`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_entries_account_id_parent` ON `remote_entries` (`account_id`, `parent`)")

            db.execSQL(
                """
                CREATE TABLE `new_folder_fetches` (
                    `account_id` TEXT NOT NULL,
                    `parent` TEXT NOT NULL,
                    `fetched_at` INTEGER NOT NULL,
                    `read_only` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `parent`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_folder_fetches` (`account_id`, `parent`, `fetched_at`, `read_only`)
                SELECT '$legacy', `parent`, `fetched_at`, `read_only` FROM `folder_fetches`
                """,
            )
            db.execSQL("DROP TABLE `folder_fetches`")
            db.execSQL("ALTER TABLE `new_folder_fetches` RENAME TO `folder_fetches`")

            db.execSQL(
                """
                CREATE TABLE `new_pins` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `account_id` TEXT NOT NULL,
                    `remote_path` TEXT NOT NULL,
                    `kind` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    `status` TEXT NOT NULL,
                    `status_detail` TEXT,
                    `last_success_at` INTEGER,
                    `last_run_json` TEXT,
                    `cursor` TEXT,
                    `last_full_walk_at` INTEGER,
                    `holding` INTEGER NOT NULL,
                    `held_count` INTEGER NOT NULL,
                    `local_bytes` INTEGER NOT NULL,
                    `has_baseline` INTEGER NOT NULL,
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_pins`
                    (`id`, `account_id`, `remote_path`, `kind`, `created_at`, `status`, `status_detail`,
                     `last_success_at`, `last_run_json`, `cursor`, `last_full_walk_at`, `holding`,
                     `held_count`, `local_bytes`, `has_baseline`)
                SELECT `id`, '$legacy', `remote_path`, `kind`, `created_at`, `status`, `status_detail`,
                       `last_success_at`, `last_run_json`, `cursor`, `last_full_walk_at`, `holding`,
                       `held_count`, `local_bytes`, `has_baseline`
                FROM `pins`
                """,
            )
            db.execSQL("DROP TABLE `pins`")
            db.execSQL("ALTER TABLE `new_pins` RENAME TO `pins`")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_pins_account_id_remote_path` ON `pins` (`account_id`, `remote_path`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_pins_account_id_id` ON `pins` (`account_id`, `id`)")

            db.execSQL(
                """
                CREATE TABLE `new_baseline` (
                    `account_id` TEXT NOT NULL,
                    `pin_id` INTEGER NOT NULL,
                    `rel` TEXT NOT NULL,
                    `local_sig` TEXT NOT NULL,
                    `remote_sig` TEXT NOT NULL,
                    `is_dir` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `pin_id`, `rel`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(`account_id`, `pin_id`) REFERENCES `pins`(`account_id`, `id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_baseline` (`account_id`, `pin_id`, `rel`, `local_sig`, `remote_sig`, `is_dir`)
                SELECT '$legacy', `pin_id`, `rel`, `local_sig`, `remote_sig`, `is_dir`
                FROM `legacy_backup_baseline`
                """,
            )
            db.execSQL("DROP TABLE `baseline`")
            db.execSQL("ALTER TABLE `new_baseline` RENAME TO `baseline`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_baseline_account_id_pin_id` ON `baseline` (`account_id`, `pin_id`)")
            db.execSQL("DROP TABLE `legacy_backup_baseline`")

            db.execSQL(
                """
                CREATE TABLE `new_sync_issues` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `account_id` TEXT NOT NULL,
                    `pin_id` INTEGER NOT NULL,
                    `rel` TEXT NOT NULL,
                    `kind` TEXT NOT NULL,
                    `detail` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(`account_id`, `pin_id`) REFERENCES `pins`(`account_id`, `id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_sync_issues` (`id`, `account_id`, `pin_id`, `rel`, `kind`, `detail`, `created_at`)
                SELECT `id`, '$legacy', `pin_id`, `rel`, `kind`, `detail`, `created_at`
                FROM `legacy_backup_sync_issues`
                """,
            )
            db.execSQL("DROP TABLE `sync_issues`")
            db.execSQL("ALTER TABLE `new_sync_issues` RENAME TO `sync_issues`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_sync_issues_account_id_pin_id` ON `sync_issues` (`account_id`, `pin_id`)")
            db.execSQL("DROP TABLE `legacy_backup_sync_issues`")

            db.execSQL(
                """
                CREATE TABLE `new_transfers` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `account_id` TEXT NOT NULL,
                    `direction` TEXT NOT NULL,
                    `remote_path` TEXT NOT NULL,
                    `local_uri` TEXT NOT NULL,
                    `display_name` TEXT NOT NULL,
                    `size` INTEGER NOT NULL,
                    `bytes_done` INTEGER NOT NULL,
                    `state` TEXT NOT NULL,
                    `error` TEXT,
                    `created_at` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    `work_id` TEXT,
                    `purpose` TEXT NOT NULL,
                    `mime` TEXT,
                    `remote_sig` TEXT,
                    `expect` TEXT,
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_transfers`
                    (`id`, `account_id`, `direction`, `remote_path`, `local_uri`, `display_name`, `size`,
                     `bytes_done`, `state`, `error`, `created_at`, `updated_at`, `work_id`, `purpose`,
                     `mime`, `remote_sig`, `expect`)
                SELECT `id`, '$legacy', `direction`, `remote_path`, `local_uri`, `display_name`, `size`,
                       `bytes_done`, `state`, `error`, `created_at`, `updated_at`, `work_id`, `purpose`,
                       `mime`, `remote_sig`, `expect`
                FROM `transfers`
                """,
            )
            db.execSQL("DROP TABLE `transfers`")
            db.execSQL("ALTER TABLE `new_transfers` RENAME TO `transfers`")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_transfers_account_id_state` ON `transfers` (`account_id`, `state`)")

            db.execSQL(
                """
                CREATE TABLE `new_upload_bookmarks` (
                    `account_id` TEXT NOT NULL,
                    `key` TEXT NOT NULL,
                    `upload_id` TEXT NOT NULL,
                    `remote` TEXT NOT NULL,
                    `local_path` TEXT NOT NULL,
                    `size` INTEGER NOT NULL,
                    `mtime` INTEGER NOT NULL,
                    `chunk_size` INTEGER NOT NULL,
                    `offset` INTEGER NOT NULL,
                    `hash` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `key`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_upload_bookmarks`
                    (`account_id`, `key`, `upload_id`, `remote`, `local_path`, `size`, `mtime`, `chunk_size`, `offset`, `hash`, `created_at`)
                SELECT '$legacy', `key`, `upload_id`, `remote`, `local_path`, `size`, `mtime`, `chunk_size`, `offset`, `hash`, `created_at`
                FROM `upload_bookmarks`
                """,
            )
            db.execSQL("DROP TABLE `upload_bookmarks`")
            db.execSQL("ALTER TABLE `new_upload_bookmarks` RENAME TO `upload_bookmarks`")

            db.execSQL(
                """
                CREATE TABLE `new_shares_cache` (
                    `account_id` TEXT NOT NULL,
                    `id` INTEGER NOT NULL,
                    `token` TEXT NOT NULL,
                    `url` TEXT NOT NULL,
                    `remote_path` TEXT NOT NULL,
                    `has_pin` INTEGER NOT NULL,
                    `expires_at` INTEGER,
                    `max_downloads` INTEGER,
                    `download_count` INTEGER NOT NULL,
                    `state` TEXT NOT NULL,
                    `created_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `id`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_shares_cache`
                    (`account_id`, `id`, `token`, `url`, `remote_path`, `has_pin`, `expires_at`,
                     `max_downloads`, `download_count`, `state`, `created_at`)
                SELECT '$legacy', `id`, `token`, `url`, `remote_path`, `has_pin`, `expires_at`,
                       `max_downloads`, `download_count`, `state`, `created_at`
                FROM `shares_cache`
                """,
            )
            db.execSQL("DROP TABLE `shares_cache`")
            db.execSQL("ALTER TABLE `new_shares_cache` RENAME TO `shares_cache`")

            db.execSQL(
                """
                CREATE TABLE `new_notif_state` (
                    `account_id` TEXT NOT NULL,
                    `last_seen_id` INTEGER NOT NULL,
                    `last_poll_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_notif_state` (`account_id`, `last_seen_id`, `last_poll_at`)
                SELECT '$legacy', `last_seen_id`, `last_poll_at` FROM `notif_state` WHERE `id` = 1
                """,
            )
            db.execSQL("DROP TABLE `notif_state`")
            db.execSQL("ALTER TABLE `new_notif_state` RENAME TO `notif_state`")

            db.execSQL(
                """
                CREATE TABLE `new_shown_notifications` (
                    `account_id` TEXT NOT NULL,
                    `id` INTEGER NOT NULL,
                    `shown_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_id`, `id`),
                    FOREIGN KEY(`account_id`) REFERENCES `accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """,
            )
            db.execSQL(
                """
                INSERT INTO `new_shown_notifications` (`account_id`, `id`, `shown_at`)
                SELECT '$legacy', `id`, `shown_at` FROM `shown_notifications`
                """,
            )
            db.execSQL("DROP TABLE `shown_notifications`")
            db.execSQL("ALTER TABLE `new_shown_notifications` RENAME TO `shown_notifications`")
        }
    }
    /** Existing pins become offline-enabled favorites; new favorites may choose offline sync later. */
    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            val alreadyAdded = db.query("PRAGMA table_info(pins)").use { cursor ->
                val nameColumn = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    found = found || cursor.getString(nameColumn) == "offline_enabled"
                }
                found
            }
            if (!alreadyAdded) {
                db.execSQL("ALTER TABLE pins ADD COLUMN offline_enabled INTEGER NOT NULL DEFAULT 1")
            }
        }
    }

}
