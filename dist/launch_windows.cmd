@echo off
rem JVM options live in jvm.options, shared by every launcher.
set CLASSPATH_OPTIONS=-classpath "%~dp0classpath/*"
set JAVA_BIN=%~dp0windows\bin\java.exe
set LOGGING_CONFIG=%~dp0windows\conf\logging.properties
if defined JLS_JVM_OPTS (
    "%JAVA_BIN%" @"%~dp0jvm.options" %JLS_JVM_OPTS% -Djava.util.logging.config.file="%LOGGING_CONFIG%" %CLASSPATH_OPTIONS% %*
) else (
    "%JAVA_BIN%" @"%~dp0jvm.options" -Xmx2g -Xms512m -XX:MaxHeapFreeRatio=50 -XX:MinHeapFreeRatio=20 -XX:+UseStringDeduplication -Djava.util.logging.config.file="%LOGGING_CONFIG%" %CLASSPATH_OPTIONS% %*
)
