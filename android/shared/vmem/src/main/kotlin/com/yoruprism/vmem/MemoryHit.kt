package com.yoruprism.vmem

import android.os.Parcel
import android.os.Parcelable

data class MemoryHit(
    val id: Long,
    val content: String,
    val type: Int,
    val imp: Float,
    val state: Int,
    val kp: Float,
    val createdAt: Long,
    val source: Int = 0,
    val hitCount: Int = 0
) : Parcelable {

    constructor(p: Parcel) : this(
        p.readLong(),
        p.readString() ?: "",
        p.readInt(),
        p.readFloat(),
        p.readInt(),
        p.readFloat(),
        p.readLong(),
        p.readInt(),
        p.readInt()
    )

    override fun writeToParcel(p: Parcel, flags: Int) {
        p.writeLong(id)
        p.writeString(content)
        p.writeInt(type)
        p.writeFloat(imp)
        p.writeInt(state)
        p.writeFloat(kp)
        p.writeLong(createdAt)
        p.writeInt(source)
        p.writeInt(hitCount)
    }

    override fun describeContents(): Int = 0

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<MemoryHit> = object : Parcelable.Creator<MemoryHit> {
            override fun createFromParcel(p: Parcel): MemoryHit = MemoryHit(p)
            override fun newArray(size: Int): Array<MemoryHit?> = arrayOfNulls(size)
        }
    }
}
