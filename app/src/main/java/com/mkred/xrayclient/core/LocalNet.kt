package com.mkred.xrayclient.core

import java.math.BigInteger
import java.net.InetAddress

/**
 * Локальная сеть мимо VPN: адреса роутера, принтера, NAS, телевизоров не попадают в туннель вовсе.
 * На Android 13+ диапазоны исключаются через excludeRoute, на старых — маршруты
 * собираются как «весь интернет минус эти диапазоны».
 */
object LocalNet {

    /** Частные, link-local и multicast (поиск Chromecast/DLNA/AirPlay по mDNS и SSDP). */
    val V4 = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "224.0.0.0/4",
        "255.255.255.255/32",
    )
    val V6 = listOf(
        "fc00::/7",
        "fe80::/10",
        "ff00::/8",
    )

    data class Cidr(val address: InetAddress, val prefix: Int) {
        override fun toString() = "${address.hostAddress}/$prefix"
    }

    fun parse(cidr: String): Cidr {
        val (a, p) = cidr.split('/')
        return Cidr(InetAddress.getByName(a), p.toInt())
    }

    /**
     * Минимальный набор префиксов, покрывающий всё адресное пространство семейства
     * (bits = 32 или 128), кроме [excluded].
     */
    fun complement(excluded: List<String>, bits: Int): List<Cidr> {
        val ex = excluded.map(::parse).map { toRange(it, bits) }.sortedBy { it.first }
        val out = mutableListOf<Cidr>()
        var start = BigInteger.ZERO
        val end = BigInteger.ONE.shiftLeft(bits) // не включительно
        for ((lo, hi) in ex) {
            if (lo > start) cover(start, lo, bits, out)
            if (hi > start) start = hi
        }
        if (start < end) cover(start, end, bits, out)
        return out
    }

    /** [lo, hi) — полуинтервал адресов. */
    private fun toRange(c: Cidr, bits: Int): Pair<BigInteger, BigInteger> {
        val lo = BigInteger(1, c.address.address)
        val size = BigInteger.ONE.shiftLeft(bits - c.prefix)
        val base = lo.andNot(size - BigInteger.ONE)
        return base to base + size
    }

    /** Покрывает [lo, hi) наибольшими выровненными блоками. */
    private fun cover(lo0: BigInteger, hi: BigInteger, bits: Int, out: MutableList<Cidr>) {
        var lo = lo0
        while (lo < hi) {
            // Наибольший блок, выровненный по lo и не выходящий за hi
            var size = if (lo.signum() == 0) bits else lo.lowestSetBit
            while (size > 0 && lo + BigInteger.ONE.shiftLeft(size) > hi) size--
            out += Cidr(toAddress(lo, bits), bits - size)
            lo += BigInteger.ONE.shiftLeft(size)
        }
    }

    private fun toAddress(v: BigInteger, bits: Int): InetAddress {
        val bytes = bits / 8
        val raw = v.toByteArray()
        val buf = ByteArray(bytes)
        // toByteArray может дать лишний ведущий ноль или меньше байт
        val n = minOf(raw.size, bytes)
        System.arraycopy(raw, raw.size - n, buf, bytes - n, n)
        return InetAddress.getByAddress(buf)
    }
}
