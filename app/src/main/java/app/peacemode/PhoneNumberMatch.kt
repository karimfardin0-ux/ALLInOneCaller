package app.peacemode

// Match the same Indian national number without treating arbitrary last digits as a match.
internal fun indianNationalNumber(number: String): String? {
    val local = when {
        number.startsWith("+91") && number.length == 13 -> number.drop(3)
        number.startsWith("91") && number.length == 12 -> number.drop(2)
        number.startsWith("0") && number.length == 11 -> number.drop(1)
        number.length == 10 -> number
        else -> return null
    }
    return local.takeIf { it[0] in '1'..'9' && it.all { digit -> digit in '0'..'9' } }
}
