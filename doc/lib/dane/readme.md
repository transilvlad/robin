# DANE Library

Use this library to inspect DNS-Based Authentication of Named Entities (DANE) records for SMTP. The diagnostic lookup below lists TLSA records. For delivery decisions, use the [MX resolver](../mx/readme.md), which checks the authenticated MX and TLSA results.

## Quick Start

```java
import java.util.List;
import com.mimecast.robin.mx.dane.DaneChecker;
import com.mimecast.robin.mx.dane.DaneRecord;

// Check DANE for MX host
List<DaneRecord> records = DaneChecker.checkDane("mail.example.com");

if (!records.isEmpty()) {
    System.out.println("TLSA records found");
    for (DaneRecord record : records) {
        System.out.println(record.getUsageDescription());
    }
}
```

## CLI Tool

[Build the JAR](../../../readme.md#run-the-standalone-application) and run either example from the project root.

```bash
java -jar target/robin-jar-with-dependencies.jar --dane --domain example.com
java -jar target/robin-jar-with-dependencies.jar --dane --mx mail.example.com
```

## See Full Documentation

- Complete API documentation in source JavaDoc
- [MX Resolution with Security Policies](../mx/readme.md)
- [Usage in Robin](../../security/dane-mta-sts-usage.md)
