package com.y30.vmem

import android.os.Parcel
import android.os.Parcelable

/** 跨进程记忆条目（与 IMemoryService.aidl 的 parcelable MemoryHit 对应）。 */
data class MemoryHit(
    val id: Long,
    val content: String,
    val type: Int,
    val imp: Float,
    val state: Int,
    val kp: Float,
    val createdAt: Long,
    /** 来源（[com.y30.vmem.data.MemorySource]）。UI 据此刻区分"通知带来的"与"聊出来的"。 */
    val source: Int = 0,
    /** 被有效采用的累计次数（证明这条记忆真的被用过）。 */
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