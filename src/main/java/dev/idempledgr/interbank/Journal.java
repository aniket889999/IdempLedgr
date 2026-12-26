package dev.idempledgr.interbank;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/** Append-only log. A record is durable once append returns. */
public interface Journal extends AutoCloseable {
    void append(String... fields);
    List<String[]> readAll();
    @Override default void close() {}

    static Journal inMemory() {
        return new Journal() {
            private final List<String[]> records = new ArrayList<>();
            public void append(String... fields) { records.add(fields.clone()); }
            public List<String[]> readAll() { return List.copyOf(records); }
        };
    }

    /** One checksummed line per record, forced to disk before returning. */
    static Journal file(Path path) {
        return new FileJournal(path);
    }

    final class FileJournal implements Journal {
        private final Path path;
        private final FileChannel channel;

        FileJournal(Path path) {
            this.path = path;
            try {
                if (path.getParent() != null) Files.createDirectories(path.getParent());
                channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                channel.truncate(scan(new ArrayList<>()));   // drop a half-written last record
                channel.position(channel.size());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override public void append(String... fields) {
            ByteBuffer line = ByteBuffer.wrap(encode(fields).getBytes(StandardCharsets.UTF_8));
            try {
                while (line.hasRemaining()) channel.write(line);
                channel.force(false);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        static String encode(String... fields) {
            for (String f : fields)
                if (f.indexOf('\t') >= 0 || f.indexOf('\n') >= 0)
                    throw new IllegalArgumentException("tab or newline in journal field");
            String body = String.join("\t", fields);
            return crc(body) + "\t" + body + "\n";
        }

        @Override public List<String[]> readAll() {
            List<String[]> out = new ArrayList<>();
            try {
                scan(out);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return out;
        }

        @Override public void close() {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Reads valid records and returns the byte length they cover. */
        private long scan(List<String[]> out) throws IOException {
            byte[] data = Files.readAllBytes(path);
            int start = 0;
            for (int i = 0; i < data.length; i++) {
                if (data[i] != '\n') continue;
                String line = new String(data, start, i - start, StandardCharsets.UTF_8);
                int tab = line.indexOf('\t');
                if (tab < 0 || !crc(line.substring(tab + 1)).equals(line.substring(0, tab)))
                    throw new IOException("corrupt journal record at byte " + start + " of " + path);
                out.add(line.substring(tab + 1).split("\t", -1));
                start = i + 1;
            }
            return start;   // bytes after the last newline are an unfinished append
        }

        private static String crc(String s) {
            CRC32 c = new CRC32();
            c.update(s.getBytes(StandardCharsets.UTF_8));
            return String.format("%08x", c.getValue());
        }
    }
}
