package org.imtp.common.utils;

import io.netty.buffer.ByteBuf;

/**
 * CRC-16-CCITT (poly=0x1021, init=0xFFFF)
 */
public class CRC16Util {

    private static final int POLY = 0x1021;
    private static final int INITIAL_VALUE = 0xFFFF;

    public static short calculateCRC(byte[] data) {
        if (data == null || data.length == 0) {
            return 0;
        }
        int crc = INITIAL_VALUE;
        for (byte b : data) {
            crc = updateCrc(crc, b);
        }
        return (short) crc;
    }

    public static short calculateCRC(ByteBuf byteBuf, int offset, int length) {
        if (length <= 0) {
            return 0;
        }
        int crc = INITIAL_VALUE;
        for (int i = 0; i < length; i++) {
            crc = updateCrc(crc, byteBuf.getByte(offset + i));
        }
        return (short) crc;
    }

    private static int updateCrc(int crc, byte b) {
        crc ^= (b << 8) & 0xFFFF;
        for (int i = 0; i < 8; i++) {
            if ((crc & 0x8000) != 0) {
                crc = (crc << 1) ^ POLY;
            } else {
                crc <<= 1;
            }
            crc &= 0xFFFF;
        }
        return crc;
    }
}
