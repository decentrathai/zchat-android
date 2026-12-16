package android.content;

/**
 * JVM stand-in for {@code android.content.ContentResolver}, for plain unit tests only (ZC-2602).
 *
 * <p>The platform class makes {@code openInputStream}, {@code query} and most other members {@code final}, so a test
 * cannot hand a picked file's bytes to code that takes a {@code ContentResolver} (for example
 * {@code ImageUploadPrep.prepare}) without Robolectric, which this module does not use. Test classes precede the
 * mockable android.jar on the unit-test classpath, so this class shadows the stub, the same approach as
 * {@code android.util.Log}, {@code android.util.Base64} and {@code android.icu.util.Currency} in this source set.
 *
 * <p>It mirrors the android-36 public API member for member (generated from {@code javap} of the SDK's android.jar)
 * and every body returns the default value, exactly what the mockable jar does under
 * {@code isReturnDefaultValues = true}. The only difference is that nothing is {@code final}: a test subclasses it and
 * overrides the one member it needs.
 */
@SuppressWarnings({"unused", "rawtypes"})
public abstract class ContentResolver {
    public static final java.lang.String ANY_CURSOR_ITEM_TYPE = "vnd.android.cursor.item/*";
    public static final java.lang.String CURSOR_DIR_BASE_TYPE = "vnd.android.cursor.dir";
    public static final java.lang.String CURSOR_ITEM_BASE_TYPE = "vnd.android.cursor.item";
    public static final java.lang.String EXTRA_HONORED_ARGS = "android.content.extra.HONORED_ARGS";
    public static final java.lang.String EXTRA_REFRESH_SUPPORTED = "android.content.extra.REFRESH_SUPPORTED";
    public static final java.lang.String EXTRA_SIZE = "android.content.extra.SIZE";
    public static final java.lang.String EXTRA_TOTAL_COUNT = "android.content.extra.TOTAL_COUNT";
    public static final int NOTIFY_DELETE = 16;
    public static final int NOTIFY_INSERT = 4;
    public static final int NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS = 2;
    public static final int NOTIFY_SYNC_TO_NETWORK = 1;
    public static final int NOTIFY_UPDATE = 8;
    public static final java.lang.String QUERY_ARG_GROUP_COLUMNS = "android:query-arg-group-columns";
    public static final java.lang.String QUERY_ARG_LIMIT = "android:query-arg-limit";
    public static final java.lang.String QUERY_ARG_OFFSET = "android:query-arg-offset";
    public static final java.lang.String QUERY_ARG_SORT_COLLATION = "android:query-arg-sort-collation";
    public static final java.lang.String QUERY_ARG_SORT_COLUMNS = "android:query-arg-sort-columns";
    public static final java.lang.String QUERY_ARG_SORT_DIRECTION = "android:query-arg-sort-direction";
    public static final java.lang.String QUERY_ARG_SORT_LOCALE = "android:query-arg-sort-locale";
    public static final java.lang.String QUERY_ARG_SQL_GROUP_BY = "android:query-arg-sql-group-by";
    public static final java.lang.String QUERY_ARG_SQL_HAVING = "android:query-arg-sql-having";
    public static final java.lang.String QUERY_ARG_SQL_LIMIT = "android:query-arg-sql-limit";
    public static final java.lang.String QUERY_ARG_SQL_SELECTION = "android:query-arg-sql-selection";
    public static final java.lang.String QUERY_ARG_SQL_SELECTION_ARGS = "android:query-arg-sql-selection-args";
    public static final java.lang.String QUERY_ARG_SQL_SORT_ORDER = "android:query-arg-sql-sort-order";
    public static final int QUERY_SORT_DIRECTION_ASCENDING = 0;
    public static final int QUERY_SORT_DIRECTION_DESCENDING = 1;
    public static final java.lang.String SCHEME_ANDROID_RESOURCE = "android.resource";
    public static final java.lang.String SCHEME_CONTENT = "content";
    public static final java.lang.String SCHEME_FILE = "file";
    public static final java.lang.String SYNC_EXTRAS_ACCOUNT = "account";
    public static final java.lang.String SYNC_EXTRAS_DISCARD_LOCAL_DELETIONS = "discard_deletions";
    public static final java.lang.String SYNC_EXTRAS_DO_NOT_RETRY = "do_not_retry";
    public static final java.lang.String SYNC_EXTRAS_EXPEDITED = "expedited";
    public static final java.lang.String SYNC_EXTRAS_FORCE = "force";
    public static final java.lang.String SYNC_EXTRAS_IGNORE_BACKOFF = "ignore_backoff";
    public static final java.lang.String SYNC_EXTRAS_IGNORE_SETTINGS = "ignore_settings";
    public static final java.lang.String SYNC_EXTRAS_INITIALIZE = "initialize";
    public static final java.lang.String SYNC_EXTRAS_MANUAL = "force";
    public static final java.lang.String SYNC_EXTRAS_OVERRIDE_TOO_MANY_DELETIONS = "deletions_override";
    public static final java.lang.String SYNC_EXTRAS_REQUIRE_CHARGING = "require_charging";
    public static final java.lang.String SYNC_EXTRAS_SCHEDULE_AS_EXPEDITED_JOB = "schedule_as_expedited_job";
    public static final java.lang.String SYNC_EXTRAS_UPLOAD = "upload";
    public static final int SYNC_OBSERVER_TYPE_ACTIVE = 4;
    public static final int SYNC_OBSERVER_TYPE_PENDING = 2;
    public static final int SYNC_OBSERVER_TYPE_SETTINGS = 1;

    public ContentResolver(android.content.Context context) {}
    public android.content.ContentProviderClient acquireContentProviderClient(android.net.Uri p0) { return null; }
    public android.content.ContentProviderClient acquireContentProviderClient(java.lang.String p0) { return null; }
    public android.content.ContentProviderClient acquireUnstableContentProviderClient(android.net.Uri p0) { return null; }
    public android.content.ContentProviderClient acquireUnstableContentProviderClient(java.lang.String p0) { return null; }
    public static void addPeriodicSync(android.accounts.Account p0, java.lang.String p1, android.os.Bundle p2, long p3) {}
    public static java.lang.Object addStatusChangeListener(int p0, android.content.SyncStatusObserver p1) { return null; }
    public android.content.ContentProviderResult[] applyBatch(java.lang.String p0, java.util.ArrayList<android.content.ContentProviderOperation> p1) throws android.content.OperationApplicationException, android.os.RemoteException { return null; }
    public int bulkInsert(android.net.Uri p0, android.content.ContentValues[] p1) { return 0; }
    public android.os.Bundle call(android.net.Uri p0, java.lang.String p1, java.lang.String p2, android.os.Bundle p3) { return null; }
    public android.os.Bundle call(java.lang.String p0, java.lang.String p1, java.lang.String p2, android.os.Bundle p3) { return null; }
    public static void cancelSync(android.accounts.Account p0, java.lang.String p1) {}
    public static void cancelSync(android.content.SyncRequest p0) {}
    public void cancelSync(android.net.Uri p0) {}
    public android.net.Uri canonicalize(android.net.Uri p0) { return null; }
    public int delete(android.net.Uri p0, android.os.Bundle p1) { return 0; }
    public int delete(android.net.Uri p0, java.lang.String p1, java.lang.String[] p2) { return 0; }
    public static android.content.SyncInfo getCurrentSync() { return null; }
    public static java.util.List<android.content.SyncInfo> getCurrentSyncs() { return null; }
    public static int getIsSyncable(android.accounts.Account p0, java.lang.String p1) { return 0; }
    public static boolean getMasterSyncAutomatically() { return false; }
    public java.util.List<android.content.UriPermission> getOutgoingPersistedUriPermissions() { return null; }
    public static java.util.List<android.content.PeriodicSync> getPeriodicSyncs(android.accounts.Account p0, java.lang.String p1) { return null; }
    public java.util.List<android.content.UriPermission> getPersistedUriPermissions() { return null; }
    public java.lang.String[] getStreamTypes(android.net.Uri p0, java.lang.String p1) { return null; }
    public static android.content.SyncAdapterType[] getSyncAdapterTypes() { return null; }
    public static boolean getSyncAutomatically(android.accounts.Account p0, java.lang.String p1) { return false; }
    public java.lang.String getType(android.net.Uri p0) { return null; }
    public android.content.ContentResolver.MimeTypeInfo getTypeInfo(java.lang.String p0) { return null; }
    public android.net.Uri insert(android.net.Uri p0, android.content.ContentValues p1) { return null; }
    public android.net.Uri insert(android.net.Uri p0, android.content.ContentValues p1, android.os.Bundle p2) { return null; }
    public static boolean isSyncActive(android.accounts.Account p0, java.lang.String p1) { return false; }
    public static boolean isSyncPending(android.accounts.Account p0, java.lang.String p1) { return false; }
    public android.graphics.Bitmap loadThumbnail(android.net.Uri p0, android.util.Size p1, android.os.CancellationSignal p2) throws java.io.IOException { return null; }
    public void notifyChange(android.net.Uri p0, android.database.ContentObserver p1) {}
    public void notifyChange(android.net.Uri p0, android.database.ContentObserver p1, boolean p2) {}
    public void notifyChange(android.net.Uri p0, android.database.ContentObserver p1, int p2) {}
    public void notifyChange(java.util.Collection<android.net.Uri> p0, android.database.ContentObserver p1, int p2) {}
    public android.content.res.AssetFileDescriptor openAssetFile(android.net.Uri p0, java.lang.String p1, android.os.CancellationSignal p2) throws java.io.FileNotFoundException { return null; }
    public android.content.res.AssetFileDescriptor openAssetFileDescriptor(android.net.Uri p0, java.lang.String p1) throws java.io.FileNotFoundException { return null; }
    public android.content.res.AssetFileDescriptor openAssetFileDescriptor(android.net.Uri p0, java.lang.String p1, android.os.CancellationSignal p2) throws java.io.FileNotFoundException { return null; }
    public android.os.ParcelFileDescriptor openFile(android.net.Uri p0, java.lang.String p1, android.os.CancellationSignal p2) throws java.io.FileNotFoundException { return null; }
    public android.os.ParcelFileDescriptor openFileDescriptor(android.net.Uri p0, java.lang.String p1) throws java.io.FileNotFoundException { return null; }
    public android.os.ParcelFileDescriptor openFileDescriptor(android.net.Uri p0, java.lang.String p1, android.os.CancellationSignal p2) throws java.io.FileNotFoundException { return null; }
    public java.io.InputStream openInputStream(android.net.Uri p0) throws java.io.FileNotFoundException { return null; }
    public java.io.OutputStream openOutputStream(android.net.Uri p0) throws java.io.FileNotFoundException { return null; }
    public java.io.OutputStream openOutputStream(android.net.Uri p0, java.lang.String p1) throws java.io.FileNotFoundException { return null; }
    public android.content.res.AssetFileDescriptor openTypedAssetFile(android.net.Uri p0, java.lang.String p1, android.os.Bundle p2, android.os.CancellationSignal p3) throws java.io.FileNotFoundException { return null; }
    public android.content.res.AssetFileDescriptor openTypedAssetFileDescriptor(android.net.Uri p0, java.lang.String p1, android.os.Bundle p2) throws java.io.FileNotFoundException { return null; }
    public android.content.res.AssetFileDescriptor openTypedAssetFileDescriptor(android.net.Uri p0, java.lang.String p1, android.os.Bundle p2, android.os.CancellationSignal p3) throws java.io.FileNotFoundException { return null; }
    public android.database.Cursor query(android.net.Uri p0, java.lang.String[] p1, android.os.Bundle p2, android.os.CancellationSignal p3) { return null; }
    public android.database.Cursor query(android.net.Uri p0, java.lang.String[] p1, java.lang.String p2, java.lang.String[] p3, java.lang.String p4) { return null; }
    public android.database.Cursor query(android.net.Uri p0, java.lang.String[] p1, java.lang.String p2, java.lang.String[] p3, java.lang.String p4, android.os.CancellationSignal p5) { return null; }
    public boolean refresh(android.net.Uri p0, android.os.Bundle p1, android.os.CancellationSignal p2) { return false; }
    public void registerContentObserver(android.net.Uri p0, boolean p1, android.database.ContentObserver p2) {}
    public void releasePersistableUriPermission(android.net.Uri p0, int p1) {}
    public static void removePeriodicSync(android.accounts.Account p0, java.lang.String p1, android.os.Bundle p2) {}
    public static void removeStatusChangeListener(java.lang.Object p0) {}
    public static void requestSync(android.accounts.Account p0, java.lang.String p1, android.os.Bundle p2) {}
    public static void requestSync(android.content.SyncRequest p0) {}
    public static void setIsSyncable(android.accounts.Account p0, java.lang.String p1, int p2) {}
    public static void setMasterSyncAutomatically(boolean p0) {}
    public static void setSyncAutomatically(android.accounts.Account p0, java.lang.String p1, boolean p2) {}
    public void startSync(android.net.Uri p0, android.os.Bundle p1) {}
    public void takePersistableUriPermission(android.net.Uri p0, int p1) {}
    public android.net.Uri uncanonicalize(android.net.Uri p0) { return null; }
    public void unregisterContentObserver(android.database.ContentObserver p0) {}
    public int update(android.net.Uri p0, android.content.ContentValues p1, android.os.Bundle p2) { return 0; }
    public int update(android.net.Uri p0, android.content.ContentValues p1, java.lang.String p2, java.lang.String[] p3) { return 0; }
    public static void validateSyncExtrasBundle(android.os.Bundle p0) {}
    public static android.content.ContentResolver wrap(android.content.ContentProvider p0) { return null; }
    public static android.content.ContentResolver wrap(android.content.ContentProviderClient p0) { return null; }

    public static final class MimeTypeInfo {
        MimeTypeInfo() {}

        public java.lang.CharSequence getContentDescription() { return null; }
        public android.graphics.drawable.Icon getIcon() { return null; }
        public java.lang.CharSequence getLabel() { return null; }
    }
}
