package com.mysql.cj.jdbc;

/**
 * TEST-ONLY stand-in for MySQL Connector/J's driver class name. It exists only so the automated tests can run
 * on a computer that has no MySQL server. It is compiled into out-test/ and is never part of the real application.
 * When you run LostLink normally, the real mysql-connector-j JAR in the lib folder provides this class.
 */
public class Driver extends lostlink.FakeMySql.FakeDriver { }
