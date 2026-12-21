package com.hinnka.mycasting.protocol.airplay

/**
 * Port of `hand_garble.c` from UxPlay's PlayFair library (GPL-3.0).
 *
 * The original C code manipulates 32-bit unsigned arithmetic and 8-bit byte arrays in a
 * deliberately obfuscated way. This translation keeps exactly the same operations:
 *  - every array element is a `ByteArray` slot (`& 0xFF` on write),
 *  - intermediate values are 32-bit `Int` bit patterns, so add/mul/xor wrap identically,
 *  - divisions that were unsigned in C go through [udiv], logical shifts use `ushr`.
 *
 * Validated byte-for-byte against the original C implementation with reference vectors
 * in `PlayFairCryptoTest`.
 */
internal object PlayFairGarble {

    private fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF
    private fun ByteArray.set(i: Int, v: Int) { this[i] = (v and 0xFF).toByte() }
    private fun ByteArray.sub(i: Int, v: Int) { this[i] = ((u(i) - v) and 0xFF).toByte() }
    private fun ByteArray.add(i: Int, v: Int) { this[i] = ((u(i) + v) and 0xFF).toByte() }
    private fun ByteArray.xor(i: Int, v: Int) { this[i] = ((u(i) xor v) and 0xFF).toByte() }

    /** C unsigned-int division: interpret [a] as a 32-bit unsigned value before dividing. */
    private fun udiv(a: Int, b: Int): Int = ((a.toLong() and 0xFFFFFFFFL) / b.toLong()).toInt()

    /** `rol8` from sap_hash.c: unsigned char rotation. */
    private fun rol8(input: Int, count: Int): Int =
        ((input shl count) and 0xFF) or ((input and 0xFF) ushr (8 - count))

    /** `rol8x` from sap_hash.c: returns an un-masked value (intent: rotation in low bits). */
    private fun rol8x(input: Int, count: Int): Int =
        (input shl count) or ((input and 0xFF) ushr (8 - count))

    private fun weirdRor8(input: Int, count: Int): Int {
        if (count == 0) return 0
        val x = input and 0xFF
        return ((x ushr count) and 0xFF) or (x shl (8 - count))
    }

    private fun weirdRol8(input: Int, count: Int): Int {
        if (count == 0) return 0
        val x = input and 0xFF
        return ((x shl count) and 0xFF) or (x ushr (8 - count))
    }

    private fun weirdRol32(input: Int, count: Int): Int {
        if (count == 0) return 0
        val x = input and 0xFF
        return (x shl count) xor (x ushr (8 - count))
    }

    @Suppress("LocalVariableName", "NonAsciiCharacters")
    fun garble(buffer0: ByteArray, buffer1: ByteArray, buffer2: ByteArray, buffer3: ByteArray, buffer4: ByteArray) {
        var tmp = 0
        var tmp2 = 0
        var tmp3 = 0
        var A = 0
        var B = 0
        var C = 0
        var D = 0
        var E = 0
        var M = 0
        var J = 0
        var G = 0
        var F = 0
        var H = 0
        var K = 0
        var R = 0
        var S = 0
        var T = 0
        var U = 0
        var V = 0
        var W = 0
        var X = 0
        var Y = 0
        var Z = 0

        buffer2.set(12, (0x14 + ((((((buffer1.u(64) and 92)) or (((udiv(buffer1.u(99), 3)) and 35)))) and buffer4.u((rol8x(buffer4.u(((buffer1.u(206) % 21))), 4) % 21))))))
        buffer1.set(4, (((udiv(buffer1.u(99), 5)) * (udiv(buffer1.u(99), 5))) * 2))
        buffer2.set(34, 0xb8)
        buffer1.xor(153, (((buffer2.u((buffer1.u(203) % 35)) * buffer2.u((buffer1.u(203) % 35))) * buffer1.u(190))))
        buffer0.sub(3, ((((((buffer4.u((buffer1.u(205) % 21)) ushr 1)) and 80)) or 0xe6440)))
        buffer0.set(16, 0x93)
        buffer0.set(13, 0x62)
        buffer1.sub(33, ((buffer4.u((buffer1.u(36) % 21)) and 0xf6)))
        tmp2 = buffer2.u((buffer1.u(67) % 35))
        buffer2.set(12, 0x07)
        tmp = buffer0.u((buffer1.u(181) % 20))
        buffer1.sub(2, 3136)
        buffer0.set(19, buffer4.u((buffer1.u(58) % 21)))
        buffer3.set(0, (92 - buffer2.u((buffer1.u(32) % 35))))
        buffer3.set(4, (buffer2.u((buffer1.u(15) % 35)) + 0x9e))
        buffer1.add(34, (udiv(buffer4.u((((((buffer2.u((buffer1.u(15) % 35)) + 0x9e)) and 0xff)) % 21)), 5)))
        buffer0.add(19, (0xfffffee6.toInt() - ((((buffer0.u((buffer3.u(4) % 20)) ushr 1)) and 102))))
        buffer1.set(15, (((3 * ((((((buffer1.u(72) ushr ((buffer4.u((buffer1.u(190) % 21)) and 7)))) xor ((buffer1.u(72) shl ((((7 - ((buffer4.u((buffer1.u(190) % 21)) - 1))) and 7))))))) - ((3 * buffer4.u((buffer1.u(126) % 21)))))))) xor buffer1.u(15)))
        buffer0.xor(15, ((buffer2.u((buffer1.u(181) % 35)) * buffer2.u((buffer1.u(181) % 35))) * buffer2.u((buffer1.u(181) % 35))))
        buffer2.xor(4, udiv(buffer1.u(202), 3))
        A = (92 - buffer0.u((buffer3.u(0) % 20)))
        E = ((((A and 0xc6)) or (((buffer1.u(105).inv()) and 0xc6))) or ((A and ((buffer1.u(105).inv())))))
        buffer2.add(1, (((E * E) * E)))
        buffer0.xor(19, udiv(((((224 or ((buffer4.u((buffer1.u(92) % 21)) and 27)))) * buffer2.u((buffer1.u(41) % 35)))), 3))
        buffer1.add(140, weirdRor8(92, (buffer1.u(5) and 7)))
        buffer2.add(12, (((((((((buffer1.u(4).inv())) xor buffer2.u((buffer1.u(12) % 35)))) or buffer1.u(182))) and 192)) or ((((((buffer1.u(4).inv())) xor buffer2.u((buffer1.u(12) % 35)))) and buffer1.u(182)))))
        buffer1.add(36, 125)
        buffer1.set(124, rol8x((((((((74 and buffer1.u(138))) or ((((74 or buffer1.u(138))) and buffer0.u(15))))) and buffer0.u((buffer1.u(43) % 20)))) or (((((((74 and buffer1.u(138))) or ((((74 or buffer1.u(138))) and buffer0.u(15)))) or buffer0.u((buffer1.u(43) % 20)))) and 95))), 4))
        buffer3.set(8, ((((((((buffer0.u((buffer3.u(4) % 20)) and 95))) and ((((buffer4.u((buffer1.u(68) % 21)) and 46)) shl 1)))) or 16)) xor 92))
        A = (buffer1.u(177) + buffer4.u((buffer1.u(79) % 21)))
        D = (((((((A ushr 1)) or (udiv(((3 * buffer1.u(148))), 5)))) and buffer2.u(1))) or ((((A ushr 1)) and (udiv(((3 * buffer1.u(148))), 5)))))
        buffer3.set(12, ((((-34) - D))))
        A = (8 - (((buffer2.u(22) and 7))))
        B = ((buffer1.u(33) ushr ((A and 7))))
        C = (buffer1.u(33) shl ((buffer2.u(22) and 7)))
        buffer2.add(16, ((((((buffer2.u((buffer3.u(0) % 35)) and 159)) or buffer0.u((buffer3.u(4) % 20))) or 8)) - ((((B xor C)) or 128))))
        buffer0.xor(14, buffer2.u((buffer3.u(12) % 35)))
        A = weirdRol8(buffer4.u((buffer0.u((buffer1.u(201) % 20)) % 21)), ((((buffer2.u((buffer1.u(112) % 35)) shl 1)) and 7)))
        D = (((buffer0.u((buffer1.u(208) % 20)) and 131)) or ((buffer0.u((buffer1.u(164) % 20)) and 124)))
        buffer1.add(19, (((A and (udiv(D, 5)))) or ((((A or (udiv(D, 5)))) and 37))))
        buffer2.set(8, weirdRor8(140, (((((buffer4.u((buffer1.u(45) % 21)) + 92)) * ((buffer4.u((buffer1.u(45) % 21)) + 92)))) and 7)))
        buffer1.set(190, 56)
        buffer2.xor(8, buffer3.u(0))
        buffer1.set(53, ((udiv(((buffer0.u((buffer1.u(83) % 20)) or 204)), 5)).inv()))
        buffer0.add(13, buffer0.u((buffer1.u(41) % 20)))
        buffer0.set(10, udiv(((((buffer2.u((buffer3.u(0) % 35)) and buffer1.u(2))) or ((((buffer2.u((buffer3.u(0) % 35)) or buffer1.u(2))) and buffer3.u(12))))), 15))
        A = (((((((56 or ((buffer4.u((buffer1.u(2) % 21)) and 68)))) or buffer2.u((buffer3.u(8) % 35)))) and 42)) or ((((((buffer4.u((buffer1.u(2) % 21)) and 68)) or 56)) and buffer2.u((buffer3.u(8) % 35)))))
        buffer3.set(16, (((A * A)) + 110))
        buffer3.set(20, (202 - buffer3.u(16)))
        buffer3.set(24, buffer1.u(151))
        buffer2.xor(13, buffer4.u((buffer3.u(0) % 21)))
        B = (((((buffer2.u((buffer1.u(179) % 35)) - 38)) and 177)) or ((buffer3.u(12) and 177)))
        C = ((((buffer2.u((buffer1.u(179) % 35)) - 38))) and buffer3.u(12))
        buffer3.set(28, (30 + ((((B or C)) * ((B or C))))))
        buffer3.set(32, (buffer3.u(28) + 62))
        A = (((((buffer3.u(20) + ((buffer3.u(0) and 74)))) or (buffer4.u((buffer3.u(0) % 21)).inv()))) and 121)
        B = ((((buffer3.u(20) + ((buffer3.u(0) and 74)))) and (buffer4.u((buffer3.u(0) % 21)).inv())))
        tmp3 = ((A or B))
        C = (((((((((A or B)) xor 0xffffffa6.toInt())) or buffer3.u(0))) and 4)) or ((((((A or B)) xor 0xffffffa6.toInt())) and buffer3.u(0))))
        buffer1.set(47, (((buffer2.u((buffer1.u(89) % 35)) + C)) xor buffer1.u(47)))
        buffer3.set(36, (((((rol8((((tmp and 179)) + 68), 2) and buffer0.u(3))) or ((tmp2 and (buffer0.u(3).inv()))))) - 15))
        buffer1.xor(123, 221)
        A = ((udiv((buffer4.u((buffer3.u(0) % 21))), 3)) - buffer2.u((buffer3.u(4) % 35)))
        C = (((((((buffer3.u(0) and 163)) + 92)) and 246)) or ((buffer3.u(0) and 92)))
        E = (((((C or buffer3.u(24))) and 54)) or ((C and buffer3.u(24))))
        buffer3.set(40, (A - E))
        buffer3.set(44, ((tmp3 xor 81) xor ((((((buffer3.u(0) ushr 1)) and 101)) + 26))))
        buffer3.set(48, (buffer2.u((buffer3.u(4) % 35)) and 27))
        buffer3.set(52, 27)
        buffer3.set(56, 199)
        buffer3.set(64, (buffer3.u(4) + ((((((((((((((buffer3.u(40) or buffer3.u(24))) and 177)) or ((buffer3.u(40) and buffer3.u(24))))) and (((((((buffer4.u((buffer3.u(0) % 20)) and 177)) or 176))) or (((buffer4.u((buffer3.u(0) % 21))) and ((3).inv()))))))) or ((((((((buffer3.u(40) and buffer3.u(24))) or ((((buffer3.u(40) or buffer3.u(24))) and 177)))) and 199)) or ((((((((buffer4.u((buffer3.u(0) % 21)) and 1)) + 176)) or ((buffer4.u((buffer3.u(0) % 21)) and ((3).inv()))))) and buffer3.u(56))))))) and ((buffer3.u(52).inv())))) or buffer3.u(48)))))
        buffer2.xor(33, buffer1.u(26))
        buffer1.xor(106, (buffer3.u(20) xor 133))
        buffer2.set(30, ((((udiv(buffer3.u(64), 3)) - ((275 or ((buffer3.u(0) and 247)))))) xor buffer0.u((buffer1.u(122) % 20))))
        buffer1.set(22, (((buffer2.u((buffer1.u(90) % 35)) and 95)) or 68))
        A = (((buffer4.u((buffer3.u(36) % 21)) and 184)) or ((buffer2.u((buffer3.u(44) % 35)) and ((184).inv()))))
        buffer2.add(18, (((((A * A) * A)) ushr 1)))
        buffer2.sub(5, buffer4.u((buffer1.u(92) % 21)))
        A = (((((((buffer1.u(41) and ((24).inv()))) or ((buffer2.u((buffer1.u(183) % 35)) and 24)))) and ((buffer3.u(16) + 53)))) or ((buffer3.u(20) and buffer2.u((buffer3.u(20) % 35)))))
        B = (((buffer1.u(17) and ((buffer3.u(44).inv())))) or ((buffer0.u((buffer1.u(59) % 20)) and buffer3.u(44))))
        buffer2.xor(18, ((A * B)))
        A = (weirdRor8(buffer1.u(11), (buffer2.u((buffer1.u(28) % 35)) and 7)) and 7)
        B = (((((((buffer0.u((buffer1.u(93) % 20)) and (buffer0.u(14).inv()))) or ((buffer0.u(14) and 150)))) and ((28).inv()))) or ((buffer1.u(7) and 28)))
        buffer2.set(22, ((((((((((B or weirdRol8(buffer2.u((buffer3.u(0) % 35)), A))) and buffer2.u(33))) or ((B and weirdRol8(buffer2.u((buffer3.u(0) % 35)), A))))) + 74)) and 0xff)))
        A = buffer4.u((((buffer0.u((buffer1.u(39) % 20)) xor 217)) % 21))
        buffer0.sub(15, (((((((((buffer3.u(20) or buffer3.u(0))) and 214)) or ((buffer3.u(20) and buffer3.u(0))))) and A)) or (((((((((buffer3.u(20) or buffer3.u(0))) and 214)) or ((buffer3.u(20) and buffer3.u(0)))) or A)) and buffer3.u(32)))))
        B = ((((((((buffer2.u((buffer1.u(57) % 35)) and buffer0.u((buffer3.u(64) % 20)))) or ((((buffer0.u((buffer3.u(64) % 20)) or buffer2.u((buffer1.u(57) % 35)))) and 95))) or ((buffer3.u(64) and 45))) or 82)) and 32))
        C = (((((buffer2.u((buffer1.u(57) % 35)) and buffer0.u((buffer3.u(64) % 20)))) or ((((buffer2.u((buffer1.u(57) % 35)) or buffer0.u((buffer3.u(64) % 20)))) and 95)))) and ((((buffer3.u(64) and 45)) or 82)))
        D = (((((((udiv(buffer3.u(0), 3)) - ((buffer3.u(64) or buffer1.u(22)))))) xor ((buffer3.u(28) + 62))) xor (((B or C)))))
        T = buffer0.u((((D and 0xff)) % 20))
        buffer3.set(68, (((((buffer0.u((buffer1.u(99) % 20)) * buffer0.u((buffer1.u(99) % 20))) * buffer0.u((buffer1.u(99) % 20))) * buffer0.u((buffer1.u(99) % 20)))) or buffer2.u((buffer3.u(64) % 35))))
        U = buffer0.u((buffer1.u(50) % 20))
        W = buffer2.u((buffer1.u(138) % 35))
        X = buffer4.u((buffer1.u(39) % 21))
        Y = buffer0.u((buffer1.u(4) % 20))
        Z = buffer4.u((buffer1.u(202) % 21))
        V = buffer0.u((buffer1.u(151) % 20))
        S = buffer2.u((buffer1.u(14) % 35))
        R = buffer0.u((buffer1.u(145) % 20))
        A = (((buffer2.u((buffer3.u(68) % 35)) and buffer0.u((buffer1.u(209) % 20)))) or ((((buffer2.u((buffer3.u(68) % 35)) or buffer0.u((buffer1.u(209) % 20)))) and 24)))
        B = weirdRol8(buffer4.u((buffer1.u(127) % 21)), (buffer2.u((buffer3.u(68) % 35)) and 7))
        C = (((A and buffer0.u(10))) or ((B and (buffer0.u(10).inv()))))
        D = (7 xor ((buffer4.u((buffer2.u((buffer3.u(36) % 35)) % 21)) shl 1)))
        buffer3.set(72, (((C and 71)) or ((D and ((71).inv())))))
        buffer2.add(2, (((((((buffer0.u((buffer3.u(20) % 20)) shl 1)) and 159)) or ((buffer4.u((buffer1.u(190) % 21)) and ((159).inv()))))) and ((((((((buffer4.u((buffer3.u(64) % 21)) and 110)) or ((buffer0.u((buffer1.u(25) % 20)) and ((110).inv()))))) and ((150).inv()))) or ((buffer1.u(25) and 150))))))
        buffer2.sub(14, (((((buffer2.u((buffer3.u(20) % 35)) and ((buffer3.u(72) xor buffer2.u((buffer1.u(100) % 35)))))) and ((34).inv()))) or ((buffer1.u(97) and 34))))
        buffer0.set(17, 115)
        buffer1.xor(23, ((((((((((((buffer4.u((buffer1.u(17) % 21)) or buffer0.u((buffer3.u(20) % 20)))) and buffer3.u(72))) or ((buffer4.u((buffer1.u(17) % 21)) and buffer0.u((buffer3.u(20) % 20)))))) and (udiv(buffer1.u(50), 3)))) or (((((((((buffer4.u((buffer1.u(17) % 21)) or buffer0.u((buffer3.u(20) % 20)))) and buffer3.u(72))) or ((buffer4.u((buffer1.u(17) % 21)) and buffer0.u((buffer3.u(20) % 20))))) or (udiv(buffer1.u(50), 3)))) and 246)))) shl 1)))
        buffer0.set(13, ((((((((((((buffer0.u((buffer3.u(40) % 20)) or buffer1.u(10))) and 82)) or ((buffer0.u((buffer3.u(40) % 20)) and buffer1.u(10))))) and 209)) or ((((buffer0.u((buffer1.u(39) % 20)) shl 1)) and 46)))) ushr 1)))
        buffer2.sub(33, (buffer1.u(113) and 9))
        buffer2.sub(28, ((((((((2 or ((buffer1.u(110) and 222)))) ushr 1)) and ((223).inv()))) or ((buffer3.u(20) and 223)))))
        J = weirdRol8(((V or Z)), ((U and 7)))
        A = (((buffer2.u(16) and T)) or ((W and ((buffer2.u(16).inv())))))
        B = (((buffer1.u(33) and 17)) or ((X and ((17).inv()))))
        E = (((((Y or (udiv(((A + B)), 5)))) and 147)) or ((Y and (udiv(((A + B)), 5)))))
        M = (((buffer3.u(40) and buffer4.u(((((((buffer3.u(8) + J) + E)) and 0xff)) % 21)))) or ((((buffer3.u(40) or buffer4.u(((((((buffer3.u(8) + J) + E)) and 0xff)) % 21)))) and buffer2.u(23))))
        buffer0.set(15, ((((((((buffer4.u((buffer3.u(20) % 21)) - 48)) and ((buffer1.u(184).inv())))) or ((((buffer4.u((buffer3.u(20) % 21)) - 48)) and 189))) or ((189 and (buffer1.u(184).inv()))))) and (((M * M) * M))))
        buffer2.add(22, buffer1.u(183))
        buffer3.set(76, (((3 * buffer4.u((buffer1.u(1) % 21)))) xor buffer3.u(0)))
        A = buffer2.u((((((buffer3.u(8) + ((J + E)))) and 0xff)) % 35))
        F = (((((((buffer4.u((buffer1.u(178) % 21)) and A)) or ((((buffer4.u((buffer1.u(178) % 21)) or A)) and 209)))) * buffer0.u((buffer1.u(13) % 20)))) * ((buffer4.u((buffer1.u(26) % 21)) ushr 1)))
        G = (((((F + 0x733ffff9)) * 198) - (((((((F + 0x733ffff9)) * 396) + 212)) and 212))) + 85)
        buffer3.set(80, (((buffer3.u(36) + ((G xor 148))) + ((((G xor 107)) shl 1))) - 127))
        buffer3.set(84, ((((buffer2.u((buffer3.u(64) % 35))) and 245)) or ((buffer2.u((buffer3.u(20) % 35)) and 10))))
        A = (buffer0.u((buffer3.u(68) % 20)) or 81)
        buffer2.sub(18, ((((((A * A) * A)) and (buffer0.u(15).inv()))) or (((udiv(buffer3.u(80), 15)) and buffer0.u(15)))))
        buffer3.set(88, ((((buffer3.u(8) + J) + E) - buffer0.u((buffer1.u(160) % 20))) + (udiv(buffer4.u((buffer0.u(((((((buffer3.u(8) + J) + E)) and 255)) % 20)) % 21)), 3))))
        B = (((((R xor buffer3.u(72))) and ((198).inv()))) or ((((S * S)) and 198)))
        F = (((buffer4.u((buffer1.u(69) % 21)) and buffer1.u(172))) or ((((buffer4.u((buffer1.u(69) % 21)) or buffer1.u(172))) and ((((buffer3.u(12) - B)) + 77)))))
        buffer0.set(16, (147 - ((((buffer3.u(72) and ((((F and 251)) or 1)))) or ((((((F and 250)) or buffer3.u(72))) and 198))))))
        C = ((((buffer4.u((buffer1.u(168) % 21)) and buffer0.u((buffer1.u(29) % 20))) and 7)) or ((((buffer4.u((buffer1.u(168) % 21)) or buffer0.u((buffer1.u(29) % 20)))) and 6)))
        F = (((buffer4.u((buffer1.u(155) % 21)) and buffer1.u(105))) or ((((buffer4.u((buffer1.u(155) % 21)) or buffer1.u(105))) and 141)))
        buffer0.sub(3, buffer4.u((weirdRol32(F, C) % 21)))
        buffer1.set(5, (weirdRor8(buffer0.u(12), (((udiv(buffer0.u((buffer1.u(61) % 20)), 5)) and 7))) xor (udiv(((((buffer2.u((buffer3.u(84) % 35)).inv())) and 0xffffffff.toInt())), 5))))
        buffer1.add(198, buffer1.u(3))
        A = ((162 or buffer2.u((buffer3.u(64) % 35))))
        buffer1.add(164, (udiv(((A * A)), 5)))
        G = weirdRor8(139, ((buffer3.u(80) and 7)))
        C = ((((((buffer4.u((buffer3.u(64) % 21)) * buffer4.u((buffer3.u(64) % 21))) * buffer4.u((buffer3.u(64) % 21)))) and 95)) or ((buffer0.u((buffer3.u(40) % 20)) and ((95).inv()))))
        buffer3.set(92, (((((G and 12)) or ((buffer0.u((buffer3.u(20) % 20)) and 12))) or ((G and buffer0.u((buffer3.u(20) % 20))))) or C))
        buffer2.add(12, udiv((((((buffer1.u(103) and 32)) or ((buffer3.u(92) and (((buffer1.u(103) or 60)))))) or 16)), 3))
        buffer3.set(96, buffer1.u(143))
        buffer3.set(100, 27)
        buffer3.set(104, (((((((buffer3.u(40) and (buffer2.u(8).inv()))) or ((buffer1.u(35) and buffer2.u(8))))) and buffer3.u(64))) xor 119))
        buffer3.set(108, (238 and ((((((((buffer3.u(40) and (buffer2.u(8).inv()))) or ((buffer1.u(35) and buffer2.u(8))))) and buffer3.u(64))) shl 1))))
        buffer3.set(112, ((((buffer3.u(64).inv()) and (udiv(buffer3.u(84), 3)))) xor 49))
        buffer3.set(116, (98 and (((((buffer3.u(64).inv()) and (udiv(buffer3.u(84), 3)))) shl 1))))
        A = (((buffer1.u(35) and buffer2.u(8))) or ((buffer3.u(40) and (buffer2.u(8).inv()))))
        B = (((A and buffer3.u(64))) or ((((udiv(buffer3.u(84), 3)) and (buffer3.u(64).inv())))))
        buffer1.set(143, (buffer3.u(96) - ((((B and ((86 + ((((buffer1.u(172) and 64)) ushr 1)))))) or ((((((((((buffer1.u(172) and 65)) ushr 1)) xor 86)) or (((((buffer3.u(64).inv()) and (udiv(buffer3.u(84), 3)))) or ((((((buffer3.u(40) and (buffer2.u(8).inv()))) or ((buffer1.u(35) and buffer2.u(8))))) and buffer3.u(64))))))) and buffer3.u(100)))))))
        buffer2.set(29, 162)
        A = (((((((buffer4.u((buffer3.u(88) % 21))) and 160)) or ((buffer0.u((buffer1.u(125) % 20)) and 95)))) ushr 1))
        B = (buffer2.u((buffer1.u(149) % 35)) xor ((buffer1.u(43) * buffer1.u(43))))
        buffer0.add(15, (((B and A)) or ((((A or B)) and 115))))
        buffer3.set(120, (buffer3.u(64) - buffer0.u((buffer3.u(40) % 20))))
        buffer1.set(95, buffer4.u((buffer3.u(20) % 21)))
        A = weirdRor8(buffer2.u((buffer3.u(80) % 35)), ((((buffer2.u((buffer1.u(17) % 35)) * buffer2.u((buffer1.u(17) % 35))) * buffer2.u((buffer1.u(17) % 35)))) and 7))
        buffer0.sub(7, ((A * A)))
        buffer2.set(8, ((buffer2.u(8) - buffer1.u(184)) + (((buffer4.u((buffer1.u(202) % 21)) * buffer4.u((buffer1.u(202) % 21))) * buffer4.u((buffer1.u(202) % 21))))))
        buffer0.set(16, (((buffer2.u((buffer1.u(102) % 35)) shl 1)) and 132))
        buffer3.set(124, (((buffer4.u((buffer3.u(40) % 21)) ushr 1)) xor buffer3.u(68)))
        buffer0.sub(7, ((buffer0.u((buffer1.u(191) % 20)) - ((((((buffer4.u((buffer1.u(80) % 21)) shl 1)) and ((177).inv()))) or ((buffer4.u((buffer4.u((buffer3.u(88) % 21)) % 21)) and 177)))))))
        buffer0.set(6, buffer0.u((buffer1.u(119) % 20)))
        A = (((buffer4.u((buffer1.u(190) % 21)) and ((209).inv()))) or ((buffer1.u(118) and 209)))
        B = (buffer0.u((buffer3.u(120) % 20)) * buffer0.u((buffer3.u(120) % 20)))
        buffer0.set(12, (((buffer0.u((buffer3.u(84) % 20)) xor ((buffer2.u((buffer1.u(71) % 35)) + buffer2.u((buffer1.u(15) % 35)))))) and ((((A and B)) or ((((A or B)) and 27))))))
        B = (((buffer1.u(32) and buffer2.u((buffer3.u(88) % 35)))) or ((((buffer1.u(32) or buffer2.u((buffer3.u(88) % 35)))) and 23)))
        D = ((((((buffer4.u((buffer1.u(57) % 21)) * 231)) and 169)) or ((B and 86))))
        F = (((((((buffer0.u((buffer1.u(82) % 20)) and ((29).inv()))) or ((buffer4.u((buffer3.u(124) % 21)) and 29)))) and 190)) or ((buffer4.u(((udiv(D, 5)) % 21)) and ((190).inv()))))
        H = ((buffer0.u((buffer3.u(40) % 20)) * buffer0.u((buffer3.u(40) % 20))) * buffer0.u((buffer3.u(40) % 20)))
        K = ((((H and buffer1.u(82))) or ((H and 92))) or ((buffer1.u(82) and 92)))
        buffer3.set(128, (((((F and K)) or ((((F or K)) and 192)))) xor (udiv(D, 5))))
        buffer2.xor(25, (((((buffer0.u((buffer3.u(120) % 20)) shl 1)) * buffer1.u(5))) - ((weirdRol8(buffer3.u(76), ((buffer4.u((buffer3.u(124) % 21)) and 7))) and ((buffer3.u(20) + 110))))))
    }
}
