package nebulaserver.nbt;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class NbtCodec {
    private static final int END = 0;
    private static final int BYTE = 1;
    private static final int SHORT = 2;
    private static final int INT = 3;
    private static final int LONG = 4;
    private static final int FLOAT = 5;
    private static final int DOUBLE = 6;
    private static final int BYTE_ARRAY = 7;
    private static final int STRING = 8;
    private static final int LIST = 9;
    private static final int COMPOUND = 10;
    private static final int INT_ARRAY = 11;
    private static final int LONG_ARRAY = 12;
    private static final int MAX_COLLECTION_SIZE = 1_000_000;

    private NbtCodec() {
    }

    public static byte[] writeAnonymous(Object value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        int type = typeOf(value);
        output.writeByte(type);
        writePayload(output, type, value);
        return bytes.toByteArray();
    }

    public static Object readAnonymous(byte[] bytes) throws IOException {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int type = input.readUnsignedByte();
        Object value = readPayload(input, type);
        if (input.available() != 0) {
            throw new IOException("Trailing bytes after anonymous NBT root");
        }
        return value;
    }

    public static byte[] writeNamedCompound(String name, Map<String, Object> compound) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        output.writeByte(COMPOUND);
        writeNbtString(output, name);
        writeCompound(output, compound);
        return bytes.toByteArray();
    }

    public static Map<String, Object> readNamedCompound(byte[] bytes) throws IOException {
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(bytes));
        int type = input.readUnsignedByte();
        if (type != COMPOUND) {
            throw new IOException("NBT file root must be a compound, got type " + type);
        }
        readNbtString(input);
        Map<String, Object> value = readCompound(input);
        if (input.available() != 0) {
            throw new IOException("Trailing bytes after NBT file root");
        }
        return value;
    }

    private static void writePayload(DataOutputStream output, int type, Object value) throws IOException {
        switch (type) {
            case BYTE -> output.writeByte(value instanceof Boolean bool ? (bool ? 1 : 0) : ((Number) value).byteValue());
            case SHORT -> output.writeShort(((Number) value).shortValue());
            case INT -> output.writeInt(((Number) value).intValue());
            case LONG -> output.writeLong(((Number) value).longValue());
            case FLOAT -> output.writeFloat(((Number) value).floatValue());
            case DOUBLE -> output.writeDouble(((Number) value).doubleValue());
            case STRING -> writeNbtString(output, (String) value);
            case LIST -> writeList(output, (List<?>) value);
            case COMPOUND -> writeCompound(output, (Map<?, ?>) value);
            case INT_ARRAY -> {
                int[] values = (int[]) value;
                output.writeInt(values.length);
                for (int element : values) {
                    output.writeInt(element);
                }
            }
            case LONG_ARRAY -> {
                long[] values = (long[]) value;
                output.writeInt(values.length);
                for (long element : values) {
                    output.writeLong(element);
                }
            }
            default -> throw new IOException("Unsupported NBT tag type: " + type);
        }
    }

    private static void writeCompound(DataOutputStream output, Map<?, ?> value) throws IOException {
        for (Map.Entry<?, ?> entry : value.entrySet()) {
            if (!(entry.getKey() instanceof String name)) {
                throw new IOException("NBT compound keys must be strings");
            }
            Object child = entry.getValue();
            if (child == null) {
                throw new IOException("Null is not representable in NBT at " + name);
            }
            int type = typeOf(child);
            output.writeByte(type);
            writeNbtString(output, name);
            writePayload(output, type, child);
        }
        output.writeByte(END);
    }

    private static void writeList(DataOutputStream output, List<?> values) throws IOException {
        if (values.size() > MAX_COLLECTION_SIZE) {
            throw new IOException("NBT list is too large: " + values.size());
        }
        int elementType = listElementType(values);
        output.writeByte(elementType);
        output.writeInt(values.size());
        for (Object value : values) {
            writePayload(output, elementType, value);
        }
    }

    private static int listElementType(List<?> values) throws IOException {
        int result = END;
        for (Object value : values) {
            if (value == null) {
                throw new IOException("Null is not representable in an NBT list");
            }
            int type = typeOf(value);
            if (result == END) {
                result = type;
            } else if (type != result) {
                throw new IOException("NBT lists must contain values of one type");
            }
        }
        return result;
    }

    private static int typeOf(Object value) throws IOException {
        if (value instanceof Map<?, ?>) {
            return COMPOUND;
        }
        if (value instanceof List<?>) {
            return LIST;
        }
        if (value instanceof int[]) {
            return INT_ARRAY;
        }
        if (value instanceof long[]) {
            return LONG_ARRAY;
        }
        if (value instanceof String) {
            return STRING;
        }
        if (value instanceof Boolean) {
            return BYTE;
        }
        if (value instanceof Number number) {
            if (number instanceof BigDecimal decimal) {
                if (decimal.scale() > 0) {
                    return DOUBLE;
                }
                try {
                    decimal.intValueExact();
                    return INT;
                } catch (ArithmeticException ignored) {
                    try {
                        decimal.longValueExact();
                        return LONG;
                    } catch (ArithmeticException ignoredAgain) {
                        return DOUBLE;
                    }
                }
            }
            if (number instanceof Byte) {
                return BYTE;
            }
            if (number instanceof Short) {
                return SHORT;
            }
            if (number instanceof Integer) {
                return INT;
            }
            if (number instanceof Long) {
                return LONG;
            }
            if (number instanceof Float) {
                return FLOAT;
            }
            if (number instanceof Double) {
                return DOUBLE;
            }
        }
        throw new IOException("Unsupported JSON value in NBT: "
                + (value == null ? "null" : value.getClass().getName()));
    }

    private static void writeNbtString(DataOutputStream output, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 65_535) {
            throw new IOException("NBT string is too long");
        }
        output.writeShort(bytes.length);
        output.write(bytes);
    }

    private static Object readPayload(DataInputStream input, int type) throws IOException {
        return switch (type) {
            case BYTE -> {
                byte value = input.readByte();
                if (value == 0) {
                    yield false;
                }
                if (value == 1) {
                    yield true;
                }
                yield value;
            }
            case SHORT -> input.readShort();
            case INT -> input.readInt();
            case LONG -> input.readLong();
            case FLOAT -> input.readFloat();
            case DOUBLE -> input.readDouble();
            case STRING -> readNbtString(input);
            case LIST -> readList(input);
            case COMPOUND -> readCompound(input);
            case BYTE_ARRAY -> readByteArray(input);
            case INT_ARRAY -> readIntArray(input);
            case LONG_ARRAY -> readLongArray(input);
            default -> throw new IOException("Invalid NBT tag type: " + type);
        };
    }

    private static Map<String, Object> readCompound(DataInputStream input) throws IOException {
        Map<String, Object> entries = new LinkedHashMap<>();
        while (true) {
            int type = input.readUnsignedByte();
            if (type == END) {
                return entries;
            }
            String name = readNbtString(input);
            if (entries.putIfAbsent(name, readPayload(input, type)) != null) {
                throw new IOException("Duplicate NBT compound key: " + name);
            }
        }
    }

    private static List<Object> readList(DataInputStream input) throws IOException {
        int elementType = input.readUnsignedByte();
        int length = readCollectionLength(input);
        if (elementType == END && length != 0) {
            throw new IOException("Non-empty NBT list has TAG_End element type");
        }
        List<Object> values = new ArrayList<>(length);
        for (int index = 0; index < length; index++) {
            values.add(readPayload(input, elementType));
        }
        return values;
    }

    private static byte[] readByteArray(DataInputStream input) throws IOException {
        int length = readCollectionLength(input);
        byte[] values = new byte[length];
        input.readFully(values);
        return values;
    }

    private static int[] readIntArray(DataInputStream input) throws IOException {
        int length = readCollectionLength(input);
        int[] values = new int[length];
        for (int index = 0; index < length; index++) {
            values[index] = input.readInt();
        }
        return values;
    }

    private static long[] readLongArray(DataInputStream input) throws IOException {
        int length = readCollectionLength(input);
        long[] values = new long[length];
        for (int index = 0; index < length; index++) {
            values[index] = input.readLong();
        }
        return values;
    }

    private static int readCollectionLength(DataInputStream input) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > MAX_COLLECTION_SIZE) {
            throw new IOException("Invalid NBT collection length: " + length);
        }
        return length;
    }

    private static String readNbtString(DataInputStream input) throws IOException {
        int length = input.readUnsignedShort();
        byte[] bytes = new byte[length];
        try {
            input.readFully(bytes);
        } catch (EOFException exception) {
            throw new EOFException("Truncated NBT string");
        }
        return StandardCharsets.UTF_8.newDecoder()
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString();
    }
}
