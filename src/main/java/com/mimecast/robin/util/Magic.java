package com.mimecast.robin.util;

import com.mimecast.robin.main.Config;
import com.mimecast.robin.smtp.MessageEnvelope;
import com.mimecast.robin.smtp.connection.Connection;
import com.mimecast.robin.smtp.io.MagicInputStream;
import com.mimecast.robin.smtp.session.Session;
import com.mimecast.robin.smtp.transaction.Transaction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Magic processors.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public class Magic {
    private static final Logger log = LogManager.getLogger(Magic.class);
    private static final List<String> JVM_ARGUMENT_KEYS = buildJvmArgumentKeys();

    /**
     * Magic variable pattern.
     */
    protected final static Pattern magicVariablePattern = Pattern.compile("\\{([a-z]+)?(\\([a-z0-9-_.:;|]+\\))?\\$([a-z0-9-_.]+)(\\[([0-9?]+)](\\[([a-z0-9]+)])?)?}", Pattern.CASE_INSENSITIVE);

    /**
     * Transaction response pattern.
     */
    private static final Pattern transactionPattern = Pattern.compile("(250.*)\\s\\[[a-z0-9\\-_]+\\.[a-z]+([0-9]+)?]", Pattern.CASE_INSENSITIVE);

    /**
     * Puts magic variables in session.
     *
     * @param session Session instance.
     */
    public static void putMagic(Session session) {
        session.putMagic("robinUid", session.getUID());
        Date now = new Date();
        session.putMagic("robinYymd", new SimpleDateFormat("yyyyMMdd").format(now));
        session.putMagic("robinDate", new SimpleDateFormat(
                "E, d MMM yyyy HH:mm:ss Z",
                Config.getProperties().getLocale()
        ).format(now));

        putConfiguredMagic(session);

        for (String key : JVM_ARGUMENT_KEYS) {
            session.putMagic(key, Config.getProperties().getStringProperty(key));
        }
    }

    private static void putConfiguredMagic(Session session) {
        for (Map.Entry<String, Object> entry : Config.getProperties().getMap().entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String) {
                session.putMagic(entry.getKey(), value);
                continue;
            }

            if (value instanceof List<?> listValue) {
                List<String> strings = new ArrayList<>(listValue.size());
                for (Object item : listValue) {
                    if (item instanceof String stringValue) {
                        strings.add(stringValue);
                    }
                }
                session.putMagic(entry.getKey(), strings);
            }
        }
    }

    private static List<String> buildJvmArgumentKeys() {
        List<String> keys = new ArrayList<>();
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (!argument.startsWith("-D")) {
                continue;
            }

            int equalsIndex = argument.indexOf('=');
            keys.add(equalsIndex > 2 ? argument.substring(2, equalsIndex) : argument.substring(2));
        }
        return keys;
    }

    /**
     * Session magic replace.
     *
     * @param magicString Magic string.
     * @param session     Session instance.
     * @return Map of String, Object.
     */
    public static String magicReplace(String magicString, Session session) {
        return magicReplace(magicString, session, false);
    }

    /**
     * Checks if a string has a magic variable, with or without a function, that magic replace would replace.
     *
     * @param string String to check.
     * @return Boolean.
     */
    public static boolean hasMagicVariable(String string) {
        return magicVariablePattern.matcher(string).find();
    }

    /**
     * Session magic replace with optional null string.
     *
     * @param magicString Magic string.
     * @param session     Session instance.
     * @param nullString  Force null string for null values.
     * @return Map of String, Object.
     */
    public static String magicReplace(String magicString, Session session, boolean nullString) {
        return magicReplace(magicString, session, nullString, false);
    }

    /**
     * Session magic replace for a value of Robin's own server configuration, which can also name a Vault secret,
     * as {@code {$vault.keystore.password}}.
     * <p>Never use it for a value that a client, a message or an API request supplies: the secret would be sent
     * wherever that value goes.
     *
     * @param magicString Configured value.
     * @param session     Session instance.
     * @return Value with its variables replaced.
     * @throws IllegalStateException If Vault is enabled but does not give the secret.
     */
    public static String configMagicReplace(String magicString, Session session) {
        return magicReplace(magicString, session, false, true);
    }

    private static String magicReplace(String magicString, Session session, boolean nullString, boolean vault) {
        Matcher matcher = magicVariablePattern.matcher(magicString);

        while (matcher.find()) {
            String magicVariable = matcher.group();

            String magicFunction = matcher.group(1);
            String magicArgs = matcher.group(2);
            if (magicArgs != null) {
                magicArgs = magicArgs.replaceAll("[()]", "");
            }
            String magicName = matcher.group(3);
            String magicRow = matcher.group(5);
            String resultColumn = matcher.group(7);
            String value = null;

            // Magic variables.
            if (vault && magicName.startsWith("vault.") && VaultMagicProvider.isEnabled()) {
                value = VaultMagicProvider.getSecret(magicName);
                if (value == null) {
                    // The reference itself must not be used as the password.
                    throw new IllegalStateException("Missing required Vault secret: " + magicName);
                }
            } else if (session.hasMagic(magicName)) {
                value = getMagicValue(magicName, magicRow, session);
            }

            // Saved results.
            if (resultColumn != null && session.getSavedResults().containsKey(magicName)) {
                int resultRow = Integer.parseInt(magicRow);

                if (session.getSavedResults().get(magicName) != null &&
                        session.getSavedResults().get(magicName).get(resultRow) != null) {

                    value = String.valueOf(((Map<String, String>) session.getSavedResults().get(magicName).get(resultRow)).get(resultColumn));
                }
            }

            // Magic functions.
            if (magicFunction != null && value != null) {
                value = magicFunction(magicFunction, magicArgs, value);
            }

            if (value != null) {
                magicString = magicString.replace(magicVariable, value);

            } else if (nullString) {
                magicString = magicString.replace(magicVariable, "null");
            }
        }

        return magicString;
    }

    /**
     * Gets magic value by name.
     *
     * @param magicName Magic variable name.
     * @param row       In some cases
     * @param session   Session instance.
     * @return String.
     */
    protected static String getMagicValue(String magicName, String row, Session session) {
        String value = null;

        if (session.getMagic(magicName) instanceof String) {
            value = (String) session.getMagic(magicName);

        } else if (session.getMagic(magicName) instanceof List) {
            List<String> values = new ArrayList<>();
            for (Object entry : (List<?>) session.getMagic(magicName)) {
                if (entry instanceof String stringValue) {
                    values.add(stringValue);
                }
            }

            int key = "?".equals(row) ?
                    Random.no(values.size()) - 1 :
                    Integer.parseInt(row);

            value = values.get(key);
        }

        return value;
    }

    /**
     * Operate magic function.
     *
     * @param magicFunction Magic function.
     * @param magicArgs     Magic function arguments.
     * @param value         Input to operate on.
     * @return String.
     */
    protected static String magicFunction(String magicFunction, String magicArgs, String value) {
        switch (magicFunction) {
            case "dateToMillis":
                value = dateToMillis(value);
                break;

            case "millisToDate":
                value = millisToDate(value);
                break;

            case "toLowerCase":
                value = value.toLowerCase();
                break;

            case "toUpperCase":
                value = value.toUpperCase();
                break;

            case "patternQuote":
                value = Pattern.quote(value);
                break;

            case "strip":
                if (magicArgs != null) {
                    value = value.replaceAll(magicArgs, "");
                } else {
                    log.warn("Magic strip function requires an argument got none");
                }
                break;

            case "replace":
                if (magicArgs != null && magicArgs.contains("|")) {
                    String[] replaceArgs = magicArgs.split("\\|", 2);
                    value = value.replaceAll(Pattern.quote(replaceArgs[0]), replaceArgs[1]);
                } else {
                    log.warn("Magic replace function requires two arguments separated by | but got: {}", magicArgs);
                }
                break;
        }

        return value;
    }

    /**
     * Puts magic variables for transaction in session.
     *
     * @param transactionId Transaction id.
     * @param session       Session instance.
     */
    public static void putTransactionMagic(int transactionId, Session session) {
        session.putMagic("transactionId", String.valueOf(transactionId));

        if (!session.getSessionTransactionList().getEnvelopes().isEmpty() && transactionId >= 0) {

            // Put transaction (SMTP DATA/BDAT response).
            Transaction transaction = session.getSessionTransactionList().getEnvelopes().get(transactionId).getData();
            if (transaction != null && transaction.getResponse().startsWith("250 ")) {
                Matcher m = transactionPattern.matcher(transaction.getResponse());
                if (m.find()) {
                    String group = m.group(1);
                    session.putMagic("transactionResponse", group);
                }
            }

            // Put UID.
            session.putMagic("transactionUid", UIDExtractor.getUID(new Connection(session), transactionId));
        }
    }

    /**
     * Simple date format instance.
     */
    protected final static SimpleDateFormat millisDateFormat = new SimpleDateFormat("yyyyMMddHHmmssSSS", Config.getProperties().getLocale());
    static {
        // Use UTC for conversions to make results deterministic across environments without altering global timezone.
        millisDateFormat.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
    }

    /**
     * Converts readable date to epoch millis.
     *
     * @param dateString String of date in format: yyyyMMddHHmmssSSS
     * @return String.
     */
    public static String dateToMillis(String dateString) {
        try {
            return String.valueOf(millisDateFormat.parse(dateString).getTime());
        } catch (ParseException e) {
            log.error("Unable to convert date string to millis: {}", e.getMessage());
        }

        return dateString;
    }

    /**
     * Converts epoch millis to readable date.
     *
     * @param millisString String of epoch millis.
     * @return String.
     */
    public static String millisToDate(String millisString) {
        return millisDateFormat.format(new Date(Long.parseLong(millisString)));
    }

    /**
     * Put magic variables for envelope in session.
     *
     * @param transactionId Transaction id.
     * @param session       Session instance.
     */
    public static void putEnvelopeMagic(int transactionId, Session session) {
        MessageEnvelope envelope = session.getEnvelopes().get(transactionId);

        session.putMagic("yymd", envelope.getYymd());
        session.putMagic("msgid", envelope.getMessageId());
        session.putMagic("date", envelope.getDate());
        session.putMagic("mailfrom", envelope.getMail());
        session.putMagic("rcptto", envelope.getRcpt());

        envelope.getHeaders().forEach((key, value) -> session.putMagic("headers[" + key + "]", value));
    }

    /**
     * Envelope magic replace.
     *
     * @param string   String.
     * @param envelope MessageEnvelope instance.
     * @return Byte array.
     */
    public static String envelopeMagicReplace(String string, MessageEnvelope envelope) {
        return readLines(new MagicInputStream(new ByteArrayInputStream(string.getBytes()), envelope));
    }

    /**
     * Stream magic replace.
     *
     * @param string String.
     * @return Byte array.
     */
    public static String streamMagicReplace(String string) {
        return readLines(new MagicInputStream(new ByteArrayInputStream(string.getBytes())));
    }

    /**
     * Read lines from MagicInputStream instance.
     *
     * @param magicInputStream MagicInputStream instance.
     * @return String.
     */
    protected static String readLines(MagicInputStream magicInputStream) {
        StringBuilder stringBuilder = new StringBuilder();
        try {
            byte[] line;
            while ((line = magicInputStream.readLine()) != null) {
                stringBuilder.append(new String(line));
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }

        return stringBuilder.toString();
    }
}
