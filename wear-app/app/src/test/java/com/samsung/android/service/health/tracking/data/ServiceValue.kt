package com.samsung.android.service.health.tracking.data

import android.os.Parcel
import android.os.Parcelable

/** Test-only wire fixture. Android supplies the class name and list framing. */
internal class ServiceValue(private val value: Int, private val decimal: Float = 0f) : Parcelable {
    override fun describeContents() = 0
    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(value)
        dest.writeFloat(decimal)
        dest.writeLong(0L)
    }
}
