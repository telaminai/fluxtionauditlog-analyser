# Legacy exporter framing fixture

Generated locally using the published `com.telamin.fluxtion:fluxtion-runtime:1.1.0`
and `com.telamin:svc-admin-web:1.0.45` jars; no hosted compiler.
`LegacyExporterRecord.java` is the exact generator. Compile it with those jars and
run it with an output directory. It writes each runtime record before exporting,
and the bytes from the real nested YamlContainerWriter afterwards.

The old runtime leaves a payload newline and BOM separator literal. Exporter 1.0.45
escapes the plain separator, but leaves the BOM spelling unchanged. Runtime 1.2.0
quotes both values before export; the live hostile-input tests still exercise it.
The reader's separator grammar must remain safe for these older bytes too.

SHA-256:

- `bom-export.yaml`: `bc3e18fe0f59cf742abcd879edc316a1134a74c24a7d18e8ba2d99a4b3352ac4`
- `bom-record.txt`: `64914d87d5f9a3275a253824bf278402d385f3f74d94be7098b5b08cc4d23dab`
- `plain-export.yaml`: `62d4eb2171d180650f2de2e19c3336344c7a4f7a1bb63604d93d15f2b65f59fe`
- `plain-record.txt`: `41e0600e536fde026d997006dc63169587c78ac70406bf21bc4c87368f7bce1f`
