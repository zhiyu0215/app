package io.github.cherycontrol

/**
 * 车况快照的「新鲜度」判定。
 *
 * 注意语义：这里的「在线 / 离线」**不**代表车辆 TBOX 的真实在线状态
 * （奇瑞车列表与车况接口都没有下发在线字段，参考 App 是硬编码成「在线」的），
 * 它只表达「这份快照有多旧」。所以对外文案必须如实描述新鲜度，不要拿
 * 「在线 / 离线」误导用户以为车断网了。
 */
object VehicleDataAge {
    /** 超过这个时长才认为「离线」——旧版用 5 分钟阈值会把休眠中的正常车辆误报为离线。 */
    const val OFFLINE_MILLIS = 24L*60*60*1000

    fun date(raw: String): Long? {
        runCatching {java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()}.getOrNull()?.let {return it}
        for(pattern in listOf("yyyy-MM-dd'T'HH:mm:ssXXX","yyyy-MM-dd'T'HH:mm:ss.SSSXXX","yyyy-MM-dd HH:mm:ss","yyyyMMddHHmmss")) {
            val f=java.text.SimpleDateFormat(pattern,java.util.Locale.US).apply {isLenient=false;timeZone=java.util.TimeZone.getTimeZone("Asia/Shanghai")}
            val position=java.text.ParsePosition(0);val date=f.parse(raw,position)
            if(date!=null && position.index==raw.length && f.format(date)==raw) return date.time
        };return null
    }

    /** 快照采集时间距今的毫秒数；采集时间缺失时返回 null（未知，不当成旧数据）。 */
    fun ageMillis(collected: String, server: String, now: Long=System.currentTimeMillis()): Long? {
        val at=date(collected) ?: return null
        val ref=date(server) ?: now
        return (ref-at).coerceAtLeast(0)
    }

    /** 车况为约 N 分钟前的快照时的提示文案（阈值 5 分钟），其余返回 null。 */
    fun notice(collected: String, server: String, now: Long=System.currentTimeMillis()): String? {
        val age=ageMillis(collected,server,now) ?: return null
        return if(age>=300000) "车况为约 ${age/60000} 分钟前的快照，请以实车为准" else null
    }

    /** 如实描述新鲜度：刚刚更新 / N 分钟前更新 / N 小时前更新 / 超过 N 天未更新。 */
    fun freshness(collected: String, server: String, now: Long=System.currentTimeMillis()): String? {
        val minutes=(ageMillis(collected,server,now) ?: return null)/60000
        return when {
            minutes<1 -> "刚刚更新"
            minutes<60 -> "$minutes 分钟前更新"
            minutes<24*60 -> "${minutes/60} 小时前更新"
            else -> "超过 ${minutes/(60*24)} 天未更新"
        }
    }

    /** 是否已旧到可以标「离线」（默认 24 小时）。时间未知时不算离线。 */
    fun offline(collected: String, server: String, now: Long=System.currentTimeMillis(), threshold: Long=OFFLINE_MILLIS): Boolean {
        val age=ageMillis(collected,server,now) ?: return false
        return age>=threshold
    }
}
