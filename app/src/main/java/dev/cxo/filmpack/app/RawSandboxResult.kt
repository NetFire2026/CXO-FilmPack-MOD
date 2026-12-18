package dev.cxo.filmpack.app

import android.os.Parcel
import android.os.Parcelable

/**
 * Binder-safe return value for the RAW sandbox. AIDL cannot carry arbitrary
 * Throwable identity, so the service folds every outcome into [status] and the
 * main process rebuilds the same exception type the in-process path throws.
 */
internal class RawSandboxResult : Parcelable {
    val status: Int
    val metadata: String?
    val jpeg: ByteArray?

    constructor(status: Int, metadata: String? = null, jpeg: ByteArray? = null) {
        this.status = status
        this.metadata = metadata
        this.jpeg = jpeg
    }

    private constructor(parcel: Parcel) {
        status = parcel.readInt()
        metadata = parcel.readString()
        jpeg = parcel.createByteArray()
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(status)
        dest.writeString(metadata)
        dest.writeByteArray(jpeg)
    }

    override fun describeContents(): Int = 0

    companion object {
        const val STATUS_OK = 0
        const val STATUS_NOT_RAW = 1
        const val STATUS_CANCELLED = 2
        const val STATUS_REJECTED = 3
        const val STATUS_ERROR = 4

        @JvmField
        val CREATOR: Parcelable.Creator<RawSandboxResult> = object : Parcelable.Creator<RawSandboxResult> {
            override fun createFromParcel(source: Parcel): RawSandboxResult = RawSandboxResult(source)
            override fun newArray(size: Int): Array<RawSandboxResult?> = arrayOfNulls(size)
        }
    }
}
