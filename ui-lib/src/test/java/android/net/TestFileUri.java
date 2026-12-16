package android.net;

import android.os.Parcel;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * A plain-JVM {@code file://} {@link Uri} for unit tests (ZC-2602).
 *
 * <p>Under {@code isReturnDefaultValues = true} the mockable android.jar returns {@code null} from
 * {@code Uri.fromFile(...)} and {@code Uri.parse(...)}, so code that takes a non-null {@code Uri} cannot be
 * driven from a JVM test. {@code Uri}'s constructor is package-private, which is why this stand-in lives in
 * {@code android.net}. It answers only the scheme and the path; everything else is empty.
 */
public final class TestFileUri extends Uri {
    private final File file;

    public TestFileUri(File file) {
        this.file = file;
    }

    @Override public Uri.Builder buildUpon() { return null; }
    @Override public String getAuthority() { return null; }
    @Override public String getEncodedAuthority() { return null; }
    @Override public String getEncodedFragment() { return null; }
    @Override public String getEncodedPath() { return file.getAbsolutePath(); }
    @Override public String getEncodedQuery() { return null; }
    @Override public String getEncodedSchemeSpecificPart() { return "//" + file.getAbsolutePath(); }
    @Override public String getEncodedUserInfo() { return null; }
    @Override public String getFragment() { return null; }
    @Override public String getHost() { return null; }
    @Override public String getLastPathSegment() { return file.getName(); }
    @Override public String getPath() { return file.getAbsolutePath(); }
    @Override public List<String> getPathSegments() { return Collections.emptyList(); }
    @Override public int getPort() { return -1; }
    @Override public String getQuery() { return null; }
    @Override public String getScheme() { return "file"; }
    @Override public String getSchemeSpecificPart() { return "//" + file.getAbsolutePath(); }
    @Override public String getUserInfo() { return null; }
    @Override public boolean isHierarchical() { return true; }
    @Override public boolean isRelative() { return false; }
    @Override public String toString() { return "file://" + file.getAbsolutePath(); }
    @Override public int describeContents() { return 0; }
    @Override public void writeToParcel(Parcel dest, int flags) { }
}
