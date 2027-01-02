package com.epod.reader.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "feed_folders",
    primaryKeys = ["accountId", "folderId"],
)
data class FeedFolderEntity(
    val accountId: String,
    val folderId: String,
    val title: String,
)

@Entity(
    tableName = "feed_subscriptions",
    primaryKeys = ["accountId", "feedId"],
)
data class FeedSubscriptionEntity(
    val accountId: String,
    val feedId: String,
    val subscriptionId: String? = null,
    val title: String,
    val feedUrl: String? = null,
    val siteUrl: String? = null,
    val iconUrl: String? = null,
)

@Entity(
    tableName = "feed_folder_memberships",
    primaryKeys = ["accountId", "folderId", "feedId"],
    indices = [
        Index(value = ["accountId", "feedId"]),
    ],
)
data class FeedFolderMembershipEntity(
    val accountId: String,
    val folderId: String,
    val feedId: String,
)

@Dao
interface FeedDirectoryDao {
    @Query("SELECT * FROM feed_folders WHERE accountId = :accountId ORDER BY title COLLATE NOCASE ASC, folderId ASC")
    fun observeFolders(accountId: String): Flow<List<FeedFolderEntity>>

    @Query("SELECT * FROM feed_subscriptions WHERE accountId = :accountId ORDER BY title COLLATE NOCASE ASC, feedId ASC")
    fun observeSubscriptions(accountId: String): Flow<List<FeedSubscriptionEntity>>

    @Query("SELECT * FROM feed_folder_memberships WHERE accountId = :accountId")
    fun observeMemberships(accountId: String): Flow<List<FeedFolderMembershipEntity>>

    @Query("SELECT * FROM feed_folders WHERE accountId = :accountId ORDER BY title COLLATE NOCASE ASC, folderId ASC")
    suspend fun getFolders(accountId: String): List<FeedFolderEntity>

    @Query("SELECT * FROM feed_subscriptions WHERE accountId = :accountId ORDER BY title COLLATE NOCASE ASC, feedId ASC")
    suspend fun getSubscriptions(accountId: String): List<FeedSubscriptionEntity>

    @Query("SELECT * FROM feed_subscriptions")
    suspend fun getAllSubscriptions(): List<FeedSubscriptionEntity>

    @Query("SELECT * FROM feed_folder_memberships WHERE accountId = :accountId")
    suspend fun getMemberships(accountId: String): List<FeedFolderMembershipEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFolders(folders: List<FeedFolderEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSubscriptions(subscriptions: List<FeedSubscriptionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemberships(memberships: List<FeedFolderMembershipEntity>)

    @Query("DELETE FROM feed_folders WHERE accountId = :accountId")
    suspend fun deleteFoldersByAccount(accountId: String)

    @Query("DELETE FROM feed_subscriptions WHERE accountId = :accountId")
    suspend fun deleteSubscriptionsByAccount(accountId: String)

    @Query("DELETE FROM feed_folder_memberships WHERE accountId = :accountId")
    suspend fun deleteMembershipsByAccount(accountId: String)

    @Query("DELETE FROM feed_folders WHERE accountId NOT IN (:validAccountIds)")
    suspend fun deleteFoldersNotInAccounts(validAccountIds: List<String>)

    @Query("DELETE FROM feed_subscriptions WHERE accountId NOT IN (:validAccountIds)")
    suspend fun deleteSubscriptionsNotInAccounts(validAccountIds: List<String>)

    @Query("DELETE FROM feed_folder_memberships WHERE accountId NOT IN (:validAccountIds)")
    suspend fun deleteMembershipsNotInAccounts(validAccountIds: List<String>)

    @Query("DELETE FROM feed_folders")
    suspend fun clearAllFolders()

    @Query("DELETE FROM feed_subscriptions")
    suspend fun clearAllSubscriptions()

    @Query("DELETE FROM feed_folder_memberships")
    suspend fun clearAllMemberships()

    @Transaction
    suspend fun replaceDirectoryForAccount(
        accountId: String,
        folders: List<FeedFolderEntity>,
        subscriptions: List<FeedSubscriptionEntity>,
        memberships: List<FeedFolderMembershipEntity>,
    ) {
        deleteMembershipsByAccount(accountId)
        deleteSubscriptionsByAccount(accountId)
        deleteFoldersByAccount(accountId)
        if (folders.isNotEmpty()) upsertFolders(folders)
        if (subscriptions.isNotEmpty()) upsertSubscriptions(subscriptions)
        if (memberships.isNotEmpty()) upsertMemberships(memberships)
    }

    @Transaction
    suspend fun deleteByAccount(accountId: String) {
        deleteMembershipsByAccount(accountId)
        deleteSubscriptionsByAccount(accountId)
        deleteFoldersByAccount(accountId)
    }

    @Transaction
    suspend fun deleteOrphanedAccounts(validAccountIds: Set<String>) {
        if (validAccountIds.isEmpty()) {
            clearAll()
        } else {
            val valid = validAccountIds.toList()
            deleteMembershipsNotInAccounts(valid)
            deleteSubscriptionsNotInAccounts(valid)
            deleteFoldersNotInAccounts(valid)
        }
    }

    @Transaction
    suspend fun clearAll() {
        clearAllMemberships()
        clearAllSubscriptions()
        clearAllFolders()
    }
}
