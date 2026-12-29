# Runtime 1.1.0 consecutive invocation fixture

`LegacyTwoCalls.java` generated `two-calls.flxa` with the public runtime 1.1.0 jar
and Agrona 2.3.0. No hosted compiler. It records onEvent then afterEvent on DEMO.
The 1.42.3 reader merged them; 1.43.0 preserves both TRACE boundaries, including
for these older logs (owner-approved correction, 29 December 2026).

SHA-256: `6c6dc0fd1ff2208b0c1973709d2e786d80165ff60a14ccba2f1b918ebc616e32`.
