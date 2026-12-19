import com.ispmanager.app.data.LicenceCheck
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

fun main(args: Array<String>) {
    val data = JSONObject(File(args.single()).readText())
    val pem = data.getString("pem")
    val now = data.getLong("now")
    val rows = data.getJSONArray("licences")
    check(LicenceCheck.validCount(rows, pem, now) == 3)
    for (i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        val one = JSONArray().put(row)
        val window = LicenceCheck.windows(one, pem).single()
        check(window.serial == row.getString("serial"))
        when (window.serial) {
            "trial" -> check(window.end == window.paid && window.offline == window.end)
            "late" -> check(window.paid < now && window.end == window.paid + 259200000L)
            "long" -> check(window.offline < window.paid)
            else -> error("Unexpected serial")
        }
        val cutoff = minOf(window.end, window.offline)
        check(LicenceCheck.validCount(one, pem, cutoff - 1) == 1)
        check(LicenceCheck.validCount(one, pem, cutoff) == 0)
    }
    val old = JSONArray().put(JSONObject().put("token", data.getString("old")))
    val paid = now + 86400000L
    check(LicenceCheck.validCount(old, pem, paid - 1) == 1)
    check(LicenceCheck.validCount(old, pem, paid) == 0)
    println("Kotlin accepted server signatures and enforced offline and legacy deadlines")
}
