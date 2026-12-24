package nebulaserver.network;

import javax.crypto.Cipher;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ClientConnection implements AutoCloseable {
    private static final long KEEP_ALIVE_INTERVAL_SECONDS = 15;
    private static final Outbound STOP = new Outbound(null, null, true);

    private final Socket socket;
    private volatile InputStream input;
    private volatile OutputStream output;
    private final BlockingQueue<Outbound> outbound = new ArrayBlockingQueue<>(1024);
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile int compressionThreshold = -1;
    private volatile boolean inPlay;
    private volatile Long pendingKeepAlive;
    private volatile IOException writerFailure;

    ClientConnection(Socket socket) throws IOException {
        this.socket = socket;
        input = socket.getInputStream();
        output = socket.getOutputStream();
        Thread.startVirtualThread(this::writeLoop);
    }

    byte[] readPacket() throws IOException {
        if (writerFailure != null) {
            throw new IOException("Connection writer failed", writerFailure);
        }
        return PacketCodec.readPacket(input, compressionThreshold);
    }

    void send(byte[] packet) throws IOException {
        if (closed.get()) {
            throw new IOException("Connection is closed");
        }
        byte[] framed = PacketCodec.encodePacket(packet, compressionThreshold);
        if (!outbound.offer(new Outbound(framed, null, false))) {
            throw new IOException("Connection write queue is full");
        }
    }

    void flush() throws IOException {
        CompletableFuture<Void> completion = new CompletableFuture<>();
        if (!outbound.offer(new Outbound(null, completion, false))) {
            throw new IOException("Connection write queue is full");
        }
        try {
            completion.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for queued packets", exception);
        } catch (ExecutionException exception) {
            throw new IOException("Could not write queued packets", exception.getCause());
        }
    }

    void enableCompression(int threshold) {
        compressionThreshold = threshold;
    }

    void enableEncryption(Cipher decrypt, Cipher encrypt) {
        input = new EncryptedInputStream(input, decrypt);
        output = new EncryptedOutputStream(output, encrypt);
    }

    void enterPlay() {
        inPlay = true;
    }

    void acknowledgeKeepAlive(long id) throws IOException {
        Long pending = pendingKeepAlive;
        if (pending == null || pending != id) {
            throw new IOException("Unexpected keep-alive response");
        }
        pendingKeepAlive = null;
    }

    private void writeLoop() {
        try {
            while (!closed.get()) {
                Outbound next = outbound.poll(KEEP_ALIVE_INTERVAL_SECONDS, TimeUnit.SECONDS);
                if (next == STOP) {
                    return;
                }
                if (next != null) {
                    if (next.completion() != null) {
                        next.completion().complete(null);
                    } else {
                        write(next.packet());
                    }
                } else if (inPlay) {
                    sendKeepAlive();
                }
            }
        } catch (IOException exception) {
            writerFailure = exception;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            writerFailure = new IOException("Connection writer interrupted", exception);
        } finally {
            closed.set(true);
            try {
                socket.close();
            } catch (IOException exception) {
                if (writerFailure == null) {
                    writerFailure = exception;
                } else {
                    writerFailure.addSuppressed(exception);
                }
            }
            failQueuedWrites();
        }
    }

    private void sendKeepAlive() throws IOException {
        if (pendingKeepAlive != null) {
            throw new IOException("Client did not answer the previous keep-alive");
        }
        long id = System.nanoTime();
        pendingKeepAlive = id;
        java.io.ByteArrayOutputStream packet = new java.io.ByteArrayOutputStream();
        PacketCodec.writeVarInt(packet, 0x2e);
        new java.io.DataOutputStream(packet).writeLong(id);
        write(PacketCodec.encodePacket(packet.toByteArray(), compressionThreshold));
    }

    private void write(byte[] packet) throws IOException {
        output.write(packet);
        output.flush();
    }

    private void failQueuedWrites() {
        Outbound next;
        while ((next = outbound.poll()) != null) {
            if (next.completion() != null) {
                IOException cause = writerFailure == null
                        ? new IOException("Connection is closed")
                        : writerFailure;
                next.completion().completeExceptionally(cause);
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            outbound.offer(STOP);
            socket.close();
        }
    }

    private record Outbound(byte[] packet, CompletableFuture<Void> completion, boolean stop) {
    }
}
