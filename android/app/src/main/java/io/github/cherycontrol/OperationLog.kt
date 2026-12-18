package io.github.cherycontrol

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 操作日志（本机持久化）。
 *
 * 解析包「最近操作」只留当次会话；这里按需求改成**保留历史**：
 *  - 每页 10 条
 *  - 上限 50 条，超出后覆盖最早一条
 * 记录只来自真实下发的车控指令，不改写、不补造。
 */
object OperationLog {
 data class Entry(val title: String,val at: Long)

 const val PAGE_SIZE=10
 const val LIMIT=50
 private const val PREFS="operation_log"
 private const val KEY="entries"

 @Volatile private var cache: List<Entry>?=null

 /** 最新在前的全部记录（最多 [LIMIT] 条）。 */
 fun entries(context: Context): List<Entry> {
  cache?.let {return it}
  synchronized(this) {
   cache?.let {return it}
   val loaded=runCatching {
    val raw=context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString(KEY,"[]").orEmpty()
    val array=JSONArray(raw)
    buildList {
     for(i in 0 until array.length()) {
      val item=array.optJSONObject(i) ?: continue
      val title=item.optString("title").trim()
      if(title.isEmpty()) continue
      add(Entry(title,item.optLong("at",0L)))
     }
    }.take(LIMIT)
   }.getOrDefault(emptyList())
   cache=loaded
   return loaded
  }
 }

 fun record(context: Context,title: String) {
  val value=title.trim()
  if(value.isEmpty()) return
  synchronized(this) {
   val next=buildList {
    add(Entry(value,System.currentTimeMillis()))
    addAll(entries(context))
   }.take(LIMIT)
   cache=next
   val array=JSONArray()
   next.forEach {array.put(JSONObject().put("title",it.title).put("at",it.at))}
   context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString(KEY,array.toString()).apply()
  }
 }

 fun clear(context: Context) {
  synchronized(this) {
   cache=emptyList()
   context.applicationContext.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().remove(KEY).apply()
  }
 }

 /** 卡片与弹层统一用的单行文案：`上锁 · 12-18 09:41`。 */
 fun label(entry: Entry): String {
  if(entry.at<=0L) return entry.title
  val stamp=SimpleDateFormat("MM-dd HH:mm",Locale.CHINA).format(Date(entry.at))
  return entry.title+" · "+stamp
 }

 fun labels(context: Context): List<String> = entries(context).map {label(it)}

 fun pageCount(total: Int)=((total+PAGE_SIZE-1)/PAGE_SIZE).coerceAtLeast(1)
}
