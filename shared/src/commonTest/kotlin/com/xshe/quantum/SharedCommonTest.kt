package com.xshe.quantum

import com.xshe.quantum.api.QuantumApi
import kotlin.test.Test
import kotlin.test.assertEquals

class SharedCommonTest {

    @Test
    fun mediaUrlsEncodePathSegmentsStrictly() {
        assertEquals(
            "https://example.com/api/stream/%E6%88%BF%E9%97%B4A/%E5%8D%83%E9%87%8C%E4%B9%8B%E5%A4%96%20-%20%E5%91%A8%E6%9D%B0%E4%BC%A6%26%E8%B4%B9%E7%8E%89%E6%B8%85",
            QuantumApi.getStreamUrl("example.com", "房间A", "千里之外 - 周杰伦&费玉清")
        )
        assertEquals(
            "https://example.com/api/stream_example/%E7%88%B1%EF%BC%8C%E5%BE%88%E7%AE%80%E5%8D%95%20-%20%E9%99%B6%E5%96%86",
            QuantumApi.getExampleStreamUrl("example.com", "爱，很简单 - 陶喆")
        )
        assertEquals(
            "https://example.com/api/cover/example/a%23b%3Fc%2Fd%26e",
            QuantumApi.getExampleCoverUrl("example.com", "a#b?c/d&e")
        )
        assertEquals(
            "https://example.com/api/cover/room/a%23b%3Fc%2Fd%26e",
            QuantumApi.getRoomCoverUrl("example.com", "room", "a#b?c/d&e")
        )
    }
}
