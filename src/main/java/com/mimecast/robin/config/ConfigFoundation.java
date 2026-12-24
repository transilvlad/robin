package com.mimecast.robin.config;

import com.google.gson.Gson;
import com.mimecast.robin.config.client.ClientConfig;
import com.mimecast.robin.config.server.ServerConfig;
import com.mimecast.robin.util.Magic;
import com.mimecast.robin.util.PathUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.Serial;
import java.io.Serializable;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JSON config file loader and primitive getters provider.
 *
 * <p>This provides the default means to get lists, maps, strings, longs and booleans.
 * <p>Lists and maps are unchecked and should be checked in the extending classes.
 *
 * @see Properties
 * @see ServerConfig
 * @see ClientConfig
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public abstract class ConfigFoundation implements Serializable {
    protected static final Logger log = LogManager.getLogger(ConfigFoundation.class);
    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * Properties container.
     */
    protected Map<String, Object> map = new HashMap<>();
    private final Map<String, Map<String, Object>> loadedSourceFiles = new ConcurrentHashMap<>();

    /**
     * Constructs a new ConfigFoundation instance with given file path.
     *
     * @param path File path.
     * @throws IOException Unable to read file.
     */
    public ConfigFoundation(String path) throws IOException {
        if (PathUtils.isFile(path)) {
            String source = PathUtils.readFile(path, Charset.defaultCharset());
            String props = Magic.streamMagicReplace(source);
            map = new Gson().fromJson(SecretReferences.resolve(props), Map.class);
            if (map == null) {
                throw new IOException("Configuration must contain a JSON object");
            }
            recordLoadedSource(path, source);
        } else {
            throw new IOException("File not found: " + path);
        }
    }

    /**
     * Constructs a new ConfigFoundation instance.
     */
    protected ConfigFoundation() {
        // Clean initialisation.
    }

    /**
     * Constructs a new ConfigFoundation instance with given map.
     *
     * @param map Map.
     */
    protected ConfigFoundation(Map map) {
        this.map = map != null ? map : new HashMap<>();
    }

    /**
     * Gets instance properties map.
     *
     * @return Map.
     */
    public Map<String, Object> getMap() {
        return map;
    }

    protected void recordLoadedSource(String path, String source) {
        loadedSourceFiles.put(Path.of(path).getFileName().toString(), Map.of(
                "sha256", ConfigSourceFingerprint.sha256(source),
                "loadedAtEpochMillis", System.currentTimeMillis()));
    }

    public Map<String, Map<String, Object>> getLoadedSourceFiles() {
        return Map.copyOf(loadedSourceFiles);
    }

    public void merge(ConfigFoundation override) {
        map.putAll(override.getMap());
        loadedSourceFiles.putAll(override.getLoadedSourceFiles());
    }

    /**
     * Check a property exists.
     *
     * @param name Property name.
     * @return Boolean.
     */
    public boolean hasProperty(String name) {
        return map.containsKey(name);
    }

    /**
     * Gets String property.
     *
     * @param name Property name.
     * @return String.
     */
    public String getStringProperty(String name) {
        return getProperty(name, String.class, "text");
    }

    /**
     * Gets a property of the type its setting takes.
     *
     * @param name Property name.
     * @param type Type of the value.
     * @param form The type as an error names it.
     * @return The value, or null when there is none.
     * @throws IllegalArgumentException If the value is of another type, naming the property.
     */
    private <T> T getProperty(String name, Class<T> type, String form) {
        Object value = map.get(name);
        if (value != null && !type.isInstance(value)) {
            throw new IllegalArgumentException(name + " must be " + form + ": " + value);
        }
        return type.cast(value);
    }

    /**
     * Gets String property with default.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return String.
     */
    public String getStringProperty(String name, String def) {
        if (hasProperty(name)) {
            String value = getProperty(name, String.class, "text");
            return value != null ? value : def;
        }
        return getStringSubProperty(name, def);
    }

    /**
     * Gets String sub property with default.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return String.
     */
    private String getStringSubProperty(String name, String def) {
        BasicConfig sub = getSubConfig(name);
        return sub != null ? sub.getStringProperty(name.substring(name.indexOf('.') + 1), def) : def;
    }

    /**
     * Gets the object a dotted property name starts with.
     *
     * @param name Property name.
     * @return The object named before the first full stop, or null when there is none.
     */
    private BasicConfig getSubConfig(String name) {
        int dot = name.indexOf('.');
        return dot > 0 && hasProperty(name.substring(0, dot)) ? new BasicConfig(getMapProperty(name.substring(0, dot))) : null;
    }

    /**
     * Gets Long property.
     *
     * @param name Property name.
     * @return Long.
     */
    public Long getLongProperty(String name) {
        Object prop = map.get(name);
        if (prop != null) {
            if (prop instanceof Integer) {
                return ((Integer) prop).longValue();
            }
            if (prop instanceof Long) {
                return (Long) prop;
            }
            if (prop instanceof Short) {
                return ((Short) prop).longValue();
            }
            if (prop instanceof Double) {
                return ((Double) prop).longValue();
            }
            try {
                return Long.parseLong(getProperty(name, String.class, "a number"));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(name + " must be a number: " + prop, e);
            }
        }
        return 0L;
    }

    /**
     * Gets Long property with default.
     * <p>A name with a full stop reads a property of a nested object, as for strings.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return Long.
     */
    public Long getLongProperty(String name, Long def) {
        if (hasProperty(name)) {
            return getLongProperty(name);
        }
        BasicConfig sub = getSubConfig(name);
        return sub != null ? sub.getLongProperty(name.substring(name.indexOf('.') + 1), def) : def;
    }

    /**
     * Gets Long property with default, which must lie within bounds, such as a pool size or a timeout.
     * <p>Config classes validate such properties at load, so a value out of bounds fails startup, or
     * a reload keeps the prior snapshot, rather than failing where the value is first used.
     *
     * @param name Property name.
     * @param def  Default value.
     * @param min  Smallest value allowed.
     * @param max  Largest value allowed.
     * @return Long.
     * @throws IllegalArgumentException If the value is out of bounds.
     */
    public long getLongProperty(String name, long def, long min, long max) {
        long value = getLongProperty(name, Long.valueOf(def));
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return value;
    }

    /**
     * Gets Double property.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return Double.
     */
    public Double getDoubleProperty(String name, Double def) {
        Double value = getProperty(name, Double.class, "a number");
        return value != null ? value : def;
    }

    /**
     * Gets Boolean property.
     *
     * @param name Property name.
     * @return Boolean.
     */
    public Boolean getBooleanProperty(String name) {
        Boolean value = getProperty(name, Boolean.class, "true or false");
        return value != null && value;
    }

    /**
     * Gets Boolean property with default.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return Boolean.
     */
    public Boolean getBooleanProperty(String name, Boolean def) {
        return hasProperty(name) ? getBooleanProperty(name) : def;
    }

    /**
     * Gets List property.
     *
     * @param name Property name.
     * @return List.
     */
    public List getListProperty(String name) {
        return map.containsKey(name) ? getProperty(name, List.class, "a list") : new ArrayList<>();
    }

    /**
     * Gets List property with default.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return List.
     */
    public List getListProperty(String name, List def) {
        return hasProperty(name) ? getListProperty(name) : def;
    }

    /**
     * Gets Map property.
     *
     * @param name Property name.
     * @return Map.
     */
    public Map getMapProperty(String name) {
        return map.containsKey(name) ? getProperty(name, Map.class, "an object") : new HashMap<>();
    }

    /**
     * Gets Map property with default.
     *
     * @param name Property name.
     * @param def  Default value.
     * @return Map.
     */
    public Map getMapProperty(String name, Map def) {
        return hasProperty(name) ? getMapProperty(name) : def;
    }

    /**
     * Is empty.
     *
     * @return Boolean.
     */
    public boolean isEmpty() {
        return map == null || map.isEmpty();
    }
}
