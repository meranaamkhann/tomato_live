#!/bin/sh
# JUnit 5 tests. Needs the console launcher jar: apt install junit5, or download junit-platform-console-standalone.
set -e
JAR=${JUNIT_JAR:-/usr/share/java/junit-platform-console-standalone.jar}
javac -d out src/tomato/*.java
javac -cp "out:$JAR" -d out-test test/tomato/*.java
java -Doffer.ms=200 -Dsilent.ms=1000 -jar "$JAR" execute -cp out:out-test --scan-classpath out-test --disable-banner
