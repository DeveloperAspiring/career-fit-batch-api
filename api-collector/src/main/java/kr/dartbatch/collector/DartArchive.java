package kr.dartbatch.collector;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

import static kr.dartbatch.collector.DartFailure.require;

final class DartArchive {
    private static final int MIB = 1024 * 1024;
    private DartArchive() {}

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    static byte[] member(byte[] zip, String target, int maxMiB) {
        Path temp;
        try {
            temp = Files.createTempFile("dart-", ".zip");
        } catch (IOException ex) {
            throw new DartFailure("STORAGE");
        }
        try {
            Files.write(temp, zip);
            return extract(temp, target, maxMiB);
        } catch (IOException ex) {
            throw new DartFailure("STORAGE");
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ex) {
                throw new DartFailure("STORAGE");
            }
        }
    }

    private static byte[] extract(Path temp, String target, int maxMiB) {
        try (var file = new ZipFile(temp.toFile(), Charset.forName("MS949"))) {
            require(file.size() > 0 && file.size() <= 256, "ARCHIVE_LIMIT");
            var names = new HashSet<String>();
            long total = 0;
            var entries = file.entries();
            String match = null;
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                require(!name.contains("..") && !name.contains("\\") && !name.startsWith("/")
                        && !name.contains(":") && names.add(name.toUpperCase(Locale.ROOT)), "INVALID_MEMBER");
                require(entry.getSize() >= 0 && entry.getSize() <= 192L * MIB - total, "ARCHIVE_LIMIT");
                total += entry.getSize();
                if (target.equalsIgnoreCase(name)) match = name;
            }
            require(match != null, "MISSING_MEMBER");
            var xml = file.getEntry(match);
            require(xml.getSize() > 0 && xml.getSize() <= (long) maxMiB * MIB, "ARCHIVE_LIMIT");
            // Cross-check local headers against the central directory, including attachments.
            verifyLocalEntries(temp, file, names);
            try (var in = file.getInputStream(xml)) {
                byte[] bytes = in.readNBytes((int) xml.getSize() + 1);
                var crc = new CRC32();
                crc.update(bytes);
                require(bytes.length == xml.getSize() && crc.getValue() == xml.getCrc(), "CORRUPT_ZIP");
                return bytes;
            }
        } catch (IOException | IllegalArgumentException ex) {
            throw new DartFailure("CORRUPT_ZIP");
        }
    }

    private static void verifyLocalEntries(Path temp, ZipFile central, HashSet<String> names) throws IOException {
        try (var stream = new ZipInputStream(Files.newInputStream(temp), Charset.forName("MS949"))) {
            byte[] buffer = new byte[32768];
            for (var local = stream.getNextEntry(); local != null; local = stream.getNextEntry()) {
                var expected = central.getEntry(local.getName());
                require(expected != null && local.getName().equals(expected.getName())
                        && names.remove(local.getName().toUpperCase(Locale.ROOT))
                        && local.getMethod() == expected.getMethod(), "HEADER_MISMATCH");
                long size = 0;
                for (int read; (read = stream.read(buffer)) != -1; ) {
                    size += read;
                    require(size <= expected.getSize(), "ARCHIVE_LIMIT");
                }
                require(size == expected.getSize() && local.getCrc() == expected.getCrc()
                        && local.getCompressedSize() == expected.getCompressedSize(), "HEADER_MISMATCH");
            }
            require(names.isEmpty(), "HEADER_MISMATCH");
        }
    }

    static String company(byte[] xml, String expected) {
        return issuer(xml, expected, "").name();
    }

    static OpenDartClient.Issuer issuer(byte[] xml, String expected, String registryHash) {
        return read(xml, reader -> {
            OpenDartClient.Issuer found = null;
            while (reader.hasNext()) {
                if (reader.next() != XMLStreamConstants.START_ELEMENT || !"list".equals(reader.getLocalName())) continue;
                String code = null;
                String name = null;
                String stock = null;
                while (reader.hasNext()) {
                    int event = reader.next();
                    if (event == XMLStreamConstants.END_ELEMENT && "list".equals(reader.getLocalName())) break;
                    if (event != XMLStreamConstants.START_ELEMENT) continue;
                    switch (reader.getLocalName()) {
                        case "corp_code" -> {
                            require(code == null, "INVALID_REGISTRY");
                            code = reader.getElementText().strip();
                        }
                        case "stock_code" -> stock = reader.getElementText().strip();
                            case "corp_name" -> {
                            require(name == null, "INVALID_REGISTRY");
                            name = reader.getElementText().strip();
                        }
                        case "list" -> throw new DartFailure("INVALID_REGISTRY");
                    }
                }
                if (expected.equals(code)) {
                    require(found == null && name != null && !name.isBlank(), "AMBIGUOUS_ISSUER");
                    found = new OpenDartClient.Issuer(name, registryHash, stock);
                }
            }
            require(found != null, "UNKNOWN_ISSUER");
            return found;
        });
    }

    static String errorCode(byte[] xml) {
        return read(xml, reader -> {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && "status".equals(reader.getLocalName()))
                    return reader.getElementText().strip();
            }
            throw new DartFailure("INVALID_RESPONSE");
        });
    }

    static void checkDocument(byte[] xml) {
        // Only inspect the container root. The PRIMARY parser owns body recovery, including bare '&'.
        read(xml, reader -> {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT) {
                    require("DOCUMENT".equalsIgnoreCase(reader.getLocalName()), "WRONG_DOCUMENT");
                    require(hasClosingTag(xml) || (reader.hasNext() && reader.next() == XMLStreamConstants.END_ELEMENT),
                            "TRUNCATED_DOCUMENT");
                    return true;
                }
            }
            throw new DartFailure("INVALID_XML");
        });
    }

    private static boolean hasClosingTag(byte[] xml) {
        // UTF-8 and legacy Korean encodings share the ASCII markup bytes.
        byte[] tag = "</DOCUMENT>".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        outer: for (int i = xml.length - tag.length; i >= 0; i--) {
            if (xml[i] != '<') continue;
            for (int j = 1; j < tag.length; j++) {
                if (Character.toUpperCase((char) xml[i + j]) != tag[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private interface Parser<T> {
        T parse(XMLStreamReader reader) throws XMLStreamException;
    }

    private static <T> T read(byte[] xml, Parser<T> parser) {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setXMLResolver((publicId, systemId, base, namespace) -> { throw new XMLStreamException(); });
        try {
            var reader = factory.createXMLStreamReader(new ByteArrayInputStream(xml));
            try {
                return parser.parse(new javax.xml.stream.util.StreamReaderDelegate(reader) {
                    @Override
                    public int next() throws XMLStreamException {
                        int event = super.next();
                        DartFailure.require(event != XMLStreamConstants.DTD, "INVALID_XML");
                        return event;
                    }
                });
            } finally {
                reader.close();
            }
        } catch (XMLStreamException ex) {
            throw new DartFailure("INVALID_XML");
        }
    }
}
