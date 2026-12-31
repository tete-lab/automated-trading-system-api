package com.ats.server.support

import java.net.InetAddress
import java.net.UnknownHostException
import java.net.spi.InetAddressResolver
import java.net.spi.InetAddressResolver.LookupPolicy
import java.net.spi.InetAddressResolverProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.stream.Stream

/**
 * 테스트 JVM 전체에서 이 컴퓨터가 아닌 주소의 이름 풀이를 막는다.
 * 설정이 잘못되어도 증권사, 메일, 텔레그램 서버로 요청이 나갈 수 없다. (META-INF/services로 등록)
 */
class LoopbackOnlyResolver : InetAddressResolverProvider() {
    override fun name() = "loopback-only"

    override fun get(configuration: Configuration): InetAddressResolver {
        val builtin = configuration.builtinResolver()
        val local = setOf("localhost", configuration.lookupLocalHostName())
        return object : InetAddressResolver {
            override fun lookupByName(host: String, policy: LookupPolicy): Stream<InetAddress> {
                if (host !in local) {
                    blocked += host
                    throw UnknownHostException("테스트에서는 외부 주소에 연결하지 않습니다: $host")
                }
                return builtin.lookupByName(host, policy)
            }

            override fun lookupByAddress(address: ByteArray): String = builtin.lookupByAddress(address)
        }
    }

    companion object {
        val blocked = CopyOnWriteArrayList<String>()
    }
}
