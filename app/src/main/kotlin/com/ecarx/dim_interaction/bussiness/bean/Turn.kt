package com.ecarx.dim_interaction.bussiness.bean

import android.os.Parcel
import android.os.Parcelable

/**
 * 仪表盘（DIM）导航转向包。
 *
 * 序列化顺序必须与车机 DiServer 里的同名类完全一致：
 * turnState、arrow2、streetName3、distance5、timeEstimated7、nameOfSource8、distanceToNextGuidance9。
 * 注意服务端只回读这 7 个字段（导航/距离/时间图标序号不在 Parcel 里，反序列化后为 0）。
 * distance5 与 distanceToNextGuidance9 传「米」数字符串、timeEstimated7 传「秒」数字符串，
 * 服务端 TurnBuilder 会自动格式化成「公里/米」「小时/分」。
 */
class Turn : Parcelable {
    var turnState: Int = 0
    var arrow2: Int = 1
    var streetName3: String? = null
    var distance5: String? = null
    var timeEstimated7: String? = null
    var nameOfSource8: String? = null
    var distanceToNextGuidance9: String? = null

    // 只声明无参构造：车机 ROM 里同名系统类的构造签名只有 () 和 10 参版本，
    // 父类加载器优先加载系统类时，自造 7 参构造会抛 NoSuchMethodError。赋值一律用属性 setter。
    constructor()

    @Suppress("DEPRECATION")
    constructor(source: Parcel) {
        turnState = source.readInt()
        arrow2 = source.readInt()
        streetName3 = source.readString()
        distance5 = source.readString()
        timeEstimated7 = source.readString()
        nameOfSource8 = source.readString()
        distanceToNextGuidance9 = source.readString()
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(turnState)
        dest.writeInt(arrow2)
        dest.writeString(streetName3)
        dest.writeString(distance5)
        dest.writeString(timeEstimated7)
        dest.writeString(nameOfSource8)
        dest.writeString(distanceToNextGuidance9)
    }

    override fun describeContents(): Int = 0

    companion object {
        const val STATE_ONGOING_GUIDANCE = 1
        const val STATE_END = 3

        @JvmField
        val CREATOR: Parcelable.Creator<Turn> = object : Parcelable.Creator<Turn> {
            override fun createFromParcel(source: Parcel): Turn = Turn(source)
            override fun newArray(size: Int): Array<Turn?> = arrayOfNulls(size)
        }
    }
}
