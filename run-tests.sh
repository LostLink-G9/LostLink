#!/bin/sh
# Compiles LostLink + the automated tests into out-test/ and runs them. No MySQL server needed:
# the MySQL tests use test/lostlink/FakeMySql.java, an in-memory stand-in (test-only, never used by the app).
rm -rf out-test && mkdir -p out-test/app out-test/test
javac -d out-test/app src/lostlink/*.java || exit 1
javac -cp out-test/app -d out-test/test test/lostlink/*.java test/com/mysql/cj/jdbc/Driver.java || exit 1
java -cp out-test/app:out-test/test lostlink.LostLinkTests lostlink-data.ser
