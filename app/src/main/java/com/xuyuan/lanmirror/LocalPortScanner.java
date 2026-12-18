package com.xuyuan.lanmirror;

import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Fast loopback TCP port scan used only as a fallback when mDNS fails to report
 * the wireless-debugging pairing port. adbd binds its pairing listener on
 * 127.0.0.1 within the Linux ephemeral range (32768-60999).
 */
final class LocalPortScanner {
    private LocalPortScanner() {}

    static List<Integer> scanLoopback(int startPort, int endPort, long maxMs, int maxResults) {
        Set<Integer> open = new LinkedHashSet<>();
        Selector selector = null;
        long deadline = System.nanoTime() + maxMs * 1_000_000L;
        try {
            selector = Selector.open();
            int port = startPort;
            final int batchSize = 256;
            while (port <= endPort && System.nanoTime() < deadline && open.size() < maxResults) {
                List<SocketChannel> batch = new ArrayList<>(batchSize);
                for (int i = 0; i < batchSize && port <= endPort; i++, port++) {
                    SocketChannel ch = null;
                    try {
                        ch = SocketChannel.open();
                        ch.configureBlocking(false);
                        boolean connected = ch.connect(new InetSocketAddress("127.0.0.1", port));
                        if (connected) {
                            open.add(port);
                            ch.close();
                        } else {
                            ch.register(selector, SelectionKey.OP_CONNECT, port);
                            batch.add(ch);
                        }
                    } catch (Throwable ignored) {
                        if (ch != null) {
                            try {
                                ch.close();
                            } catch (Throwable ignored2) {
                            }
                        }
                    }
                }
                if (batch.isEmpty()) continue;
                long remainingNs = deadline - System.nanoTime();
                if (remainingNs <= 0) {
                    closeAll(batch);
                    break;
                }
                long waitMs = Math.min(60L, Math.max(1L, remainingNs / 1_000_000L));
                try {
                    selector.select(waitMs);
                } catch (Throwable ignored) {
                }
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    SocketChannel ch = (SocketChannel) key.channel();
                    try {
                        if (key.isConnectable() && ch.finishConnect()) {
                            Object att = key.attachment();
                            if (att instanceof Integer) open.add((Integer) att);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try {
                            key.cancel();
                        } catch (Throwable ignored) {
                        }
                        try {
                            ch.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
                // Channels that did not complete within this short window are
                // closed with the batch; loopback connections resolve in <1ms.
                selector.selectedKeys().clear();
                closeAll(batch);
            }
        } catch (Throwable ignored) {
        } finally {
            if (selector != null) {
                try {
                    selector.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return new ArrayList<>(open);
    }

    private static void closeAll(List<SocketChannel> batch) {
        for (SocketChannel ch : batch) {
            try {
                ch.close();
            } catch (Throwable ignored) {
            }
        }
        batch.clear();
    }
}
