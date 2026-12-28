package android.net

import android.os.Parcel

/** The platform's own Uris are stubs in JVM tests. In this package because only it may extend [Uri]. */
class FakeUri(private val name: String, private val scheme: String = "content", private val authority: String = "test") : Uri() {
    override fun isHierarchical() = true
    override fun isRelative() = false
    override fun getScheme() = scheme
    override fun getSchemeSpecificPart() = name
    override fun getEncodedSchemeSpecificPart() = name
    override fun getAuthority() = authority
    override fun getEncodedAuthority() = authority
    override fun getUserInfo(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getHost(): String? = null
    override fun getPort() = -1
    override fun getPath() = name
    override fun getEncodedPath() = name
    override fun getQuery(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getFragment(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getPathSegments() = listOf(name)
    override fun getLastPathSegment() = name
    override fun buildUpon(): Builder = throw UnsupportedOperationException()
    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit
    override fun equals(other: Any?) = other is FakeUri && "$other" == "$this"
    override fun hashCode() = name.hashCode()
    override fun toString() = "$scheme://$authority/$name"
}
