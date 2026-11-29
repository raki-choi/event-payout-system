package com.portfolio.payout.event.service;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** 로컬 테스트 연결의 COMMIT 요청·응답 또는 NOWAIT 실패 직후 ROLLBACK 전송에 TCP 장애를 주입한다. */
public final class MysqlCommitFaultProxy implements AutoCloseable {

    enum Mode { BEFORE_COMMIT, DROP_COMMIT_RESPONSE, WITHHOLD_COMMIT_RESPONSE }

    private final ServerSocket listener;
    private final AtomicReference<Fault> pending = new AtomicReference<>();
    private final AtomicReference<RollbackFault> pendingRollback = new AtomicReference<>();

    public MysqlCommitFaultProxy(String host, int port) throws IOException {
        listener = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        Thread.startVirtualThread(() -> acceptConnections(host, port));
    }

    public int port() {
        return listener.getLocalPort();
    }

    CompletableFuture<Boolean> arm(long connectionId, Mode mode) {
        var fault = new Fault(connectionId, mode, new CompletableFuture<>());
        if (!pending.compareAndSet(null, fault)) {
            throw new IllegalStateException("이전 COMMIT 장애가 아직 주입되지 않았습니다.");
        }
        return fault.observed();
    }

    CompletableFuture<Void> armRollbackAfterNowait(long payoutId) {
        var fault = new RollbackFault(
                "select * from events_payouts where payout_id = " + payoutId + " for update nowait",
                new CompletableFuture<>());
        if (!pendingRollback.compareAndSet(null, fault)) {
            throw new IllegalStateException("이전 ROLLBACK 장애가 아직 주입되지 않았습니다.");
        }
        return fault.observed();
    }

    void clearFault() {
        pending.set(null);
        pendingRollback.set(null);
    }

    private void acceptConnections(String host, int port) {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                Thread.startVirtualThread(() -> relayConnection(client, host, port));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void relayConnection(Socket client, String host, int port) {
        try (client; var server = new Socket(host, port)) {
            client.setTcpNoDelay(true);
            server.setTcpNoDelay(true);
            var fromServer = server.getInputStream();
            var toClient = client.getOutputStream();
            var greeting = Packet.read(fromServer);
            int endOfVersion = 1;
            while (greeting.payload()[endOfVersion] != 0) {
                endOfVersion++;
            }
            long connectionId = Integer.toUnsignedLong(ByteBuffer.wrap(greeting.payload(), endOfVersion + 1, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).getInt());
            greeting.write(toClient);

            var responseFault = new AtomicReference<Fault>();
            Thread.startVirtualThread(() -> relayResponses(client, server, responseFault));
            var fromClient = client.getInputStream();
            var toServer = server.getOutputStream();
            RollbackFault rollback = null;
            while (true) {
                var packet = Packet.read(fromClient);
                var armedRollback = pendingRollback.get();
                if (armedRollback != null && packet.isQuery(armedRollback.lockQuery())) {
                    rollback = armedRollback;
                }
                if (rollback != null && packet.isQuery("ROLLBACK") && pendingRollback.compareAndSet(rollback, null)) {
                    rollback.observed().complete(null);
                    return;
                }
                var fault = pending.get();
                if (fault != null && fault.connectionId() == connectionId && packet.isQuery("COMMIT")
                        && pending.compareAndSet(fault, null)) {
                    if (fault.mode() == Mode.BEFORE_COMMIT) {
                        fault.observed().complete(false);
                        return;
                    }
                    responseFault.set(fault);
                }
                packet.write(toServer);
            }
        } catch (IOException disconnected) {
            // 서로 다른 TCP 연결 양쪽을 닫아 클라이언트와 서버에 단절을 전달한다.
        }
    }

    private void relayResponses(Socket client, Socket server, AtomicReference<Fault> responseFault) {
        try (client; server) {
            var fromServer = server.getInputStream();
            var toClient = client.getOutputStream();
            while (true) {
                var packet = Packet.read(fromServer);
                var fault = responseFault.getAndSet(null);
                if (fault != null) {
                    if (packet.payload().length > 0 && packet.payload()[0] == 0) {
                        fault.observed().complete(true);
                    } else {
                        fault.observed().completeExceptionally(new IOException("MySQL COMMIT 성공 패킷이 필요합니다."));
                    }
                    if (fault.mode() == Mode.WITHHOLD_COMMIT_RESPONSE) {
                        continue;
                    }
                    return;
                }
                packet.write(toClient);
            }
        } catch (IOException disconnected) {
            // 응답을 기다리는 반대 방향의 릴레이도 두 소켓이 닫히면 종료된다.
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
    }

    private record Fault(long connectionId, Mode mode, CompletableFuture<Boolean> observed) { }

    private record RollbackFault(String lockQuery, CompletableFuture<Void> observed) { }

    private record Packet(byte[] header, byte[] payload) {

        static Packet read(InputStream input) throws IOException {
            var header = input.readNBytes(4);
            if (header.length != 4) {
                throw new EOFException();
            }
            int length = Byte.toUnsignedInt(header[0])
                    | Byte.toUnsignedInt(header[1]) << 8
                    | Byte.toUnsignedInt(header[2]) << 16;
            var payload = input.readNBytes(length);
            if (payload.length != length) {
                throw new EOFException();
            }
            return new Packet(header, payload);
        }

        boolean isQuery(String expected) {
            // CLIENT_QUERY_ATTRIBUTES adds the zero-parameter count and the set count before the SQL.
            boolean plainQuery = payload.length == expected.length() + 1;
            boolean queryWithAttributes = payload.length == expected.length() + 3 && payload[1] == 0 && payload[2] == 1;
            return (plainQuery || queryWithAttributes) && payload[0] == 3
                    && expected.equalsIgnoreCase(new String(payload,
                            payload.length - expected.length(), expected.length(), StandardCharsets.US_ASCII));
        }

        void write(OutputStream output) throws IOException {
            output.write(header);
            output.write(payload);
        }
    }
}
