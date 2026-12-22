package android.net;

import android.os.Parcel;
import java.util.List;

/** Android's Uri cannot be created in JVM tests, and only its own package may extend it. */
public final class TestUri extends Uri {
    private final String text;

    public TestUri(String text) {
        this.text = text;
    }

    @Override public String toString() { return text; }
    @Override public boolean equals(Object other) { return other instanceof TestUri uri && uri.text.equals(text); }
    @Override public int hashCode() { return text.hashCode(); }

    @Override public Uri.Builder buildUpon() { throw new UnsupportedOperationException(); }
    @Override public String getAuthority() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedAuthority() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedFragment() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedPath() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedQuery() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedSchemeSpecificPart() { throw new UnsupportedOperationException(); }
    @Override public String getEncodedUserInfo() { throw new UnsupportedOperationException(); }
    @Override public String getFragment() { throw new UnsupportedOperationException(); }
    @Override public String getHost() { throw new UnsupportedOperationException(); }
    @Override public String getLastPathSegment() { throw new UnsupportedOperationException(); }
    @Override public String getPath() { throw new UnsupportedOperationException(); }
    @Override public List<String> getPathSegments() { throw new UnsupportedOperationException(); }
    @Override public int getPort() { throw new UnsupportedOperationException(); }
    @Override public String getQuery() { throw new UnsupportedOperationException(); }
    @Override public String getScheme() { throw new UnsupportedOperationException(); }
    @Override public String getSchemeSpecificPart() { throw new UnsupportedOperationException(); }
    @Override public String getUserInfo() { throw new UnsupportedOperationException(); }
    @Override public boolean isHierarchical() { throw new UnsupportedOperationException(); }
    @Override public boolean isRelative() { throw new UnsupportedOperationException(); }
    @Override public int describeContents() { return 0; }
    @Override public void writeToParcel(Parcel parcel, int flags) { throw new UnsupportedOperationException(); }
}
