package com.venfit.crawler;

import java.net.IDN;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import org.apache.hc.client5.http.DnsResolver;

/** 이름이 공개 주소로만 풀릴 때 그 주소를 준다. 연결도 이 결과로만 하므로 확인한 뒤 이름 풀이가 바뀌어도 내부로 가지 않는다. */
class PublicAddresses implements DnsResolver {

    /** 공개 주소가 아닌 대역(IANA special-purpose). */
    private static final List<Range> BLOCKED =
            List.of(
                    new Range("0.0.0.0", 8),
                    new Range("10.0.0.0", 8),
                    new Range("100.64.0.0", 10),
                    new Range("127.0.0.0", 8),
                    new Range("169.254.0.0", 16),
                    new Range("172.16.0.0", 12),
                    new Range("192.0.0.0", 24),
                    new Range("192.0.2.0", 24),
                    new Range("192.88.99.0", 24),
                    new Range("192.168.0.0", 16),
                    new Range("198.18.0.0", 15),
                    new Range("198.51.100.0", 24),
                    new Range("203.0.113.0", 24),
                    new Range("224.0.0.0", 3),
                    // 2000::/3 가운데 IPv4를 품거나(Teredo, 6to4) 예시용인 것
                    new Range("2001::", 23),
                    new Range("2001:db8::", 32),
                    new Range("2002::", 16),
                    new Range("3fff::", 20));

    /** IPv6은 이 대역만 공개 주소다. ::1, fc00::/7, fe80::/10, 64:ff9b::/96(NAT64)은 모두 밖에 있다. */
    private static final Range GLOBAL_IPV6 = new Range("2000::", 3);

    /** 주소마다 연결 제한 시간을 새로 쓰므로 앞의 몇 개만 준다. */
    static final int MAX_ADDRESSES = 3;

    static class Blocked extends UnknownHostException {}

    private final DnsResolver names;

    PublicAddresses(DnsResolver names) {
        this.names = names;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        // HttpCore는 퓨니코드 호스트를 유니코드로 풀어서 넘긴다.
        String name =
                host.codePoints().anyMatch(c -> c > 127)
                        ? IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES)
                        : host;
        InetAddress[] addresses = names.resolve(name);
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                throw new Blocked();
            }
        }
        return Arrays.copyOf(addresses, Math.min(addresses.length, MAX_ADDRESSES));
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }

    static boolean isPublic(InetAddress address) {
        byte[] ip = address.getAddress(); // ::ffff:a.b.c.d는 JDK가 IPv4로 바꿔 준다
        return (ip.length == 4 || GLOBAL_IPV6.contains(ip))
                && BLOCKED.stream().noneMatch(range -> range.contains(ip));
    }

    private record Range(byte[] start, int bits) {

        Range(String start, int bits) {
            this(literal(start), bits);
        }

        private static byte[] literal(String ip) {
            try {
                return InetAddress.getByName(ip).getAddress();
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException(e);
            }
        }

        boolean contains(byte[] ip) {
            if (ip.length != start.length) {
                return false;
            }
            for (int bit = 0; bit < bits; bit++) {
                if (((ip[bit / 8] ^ start[bit / 8]) & (0x80 >> bit % 8)) != 0) {
                    return false;
                }
            }
            return true;
        }
    }
}
