package android.net

import android.os.Parcel
import java.net.URI

class TestUri(private val raw: String) : Uri() {
    private val parsed: URI? = runCatching { URI(raw) }.getOrNull()

    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit

    override fun isHierarchical(): Boolean = parsed?.isOpaque != true
    override fun isRelative(): Boolean = parsed?.isAbsolute != true
    override fun getScheme(): String? = parsed?.scheme
    override fun getSchemeSpecificPart(): String? = parsed?.schemeSpecificPart
    override fun getEncodedSchemeSpecificPart(): String? = parsed?.rawSchemeSpecificPart
    override fun getAuthority(): String? = parsed?.authority
    override fun getEncodedAuthority(): String? = parsed?.rawAuthority
    override fun getUserInfo(): String? = parsed?.userInfo
    override fun getEncodedUserInfo(): String? = parsed?.rawUserInfo
    override fun getHost(): String? = parsed?.host
    override fun getPort(): Int = parsed?.port ?: -1
    override fun getPath(): String? = parsed?.path
    override fun getEncodedPath(): String? = parsed?.rawPath
    override fun getQuery(): String? = parsed?.query
    override fun getEncodedQuery(): String? = parsed?.rawQuery
    override fun getFragment(): String? = parsed?.fragment
    override fun getEncodedFragment(): String? = parsed?.rawFragment
    override fun getPathSegments(): MutableList<String> =
        (parsed?.path ?: "").split('/').filter { it.isNotEmpty() }.toMutableList()
    override fun getLastPathSegment(): String? = pathSegments.lastOrNull()
    override fun toString(): String = raw
    override fun buildUpon(): Builder = throw UnsupportedOperationException("Not needed in unit tests")
    override fun hashCode(): Int = raw.hashCode()
    override fun equals(other: Any?): Boolean = other is TestUri && other.raw == raw
}
