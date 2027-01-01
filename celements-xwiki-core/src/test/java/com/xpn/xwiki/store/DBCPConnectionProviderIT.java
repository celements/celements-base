package com.xpn.xwiki.store;

import static org.junit.Assert.*;
import static org.junit.Assume.*;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.sql.SQLException;

import org.hibernate.HibernateException;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.hibernate.engine.SessionFactoryImplementor;
import org.junit.Test;

/**
 * Run with -Dtest=DBCPConnectionProviderIT. For the live test set CELEMENTS_TEST_DB_PORT,
 * CELEMENTS_TEST_DB_USER and CELEMENTS_TEST_DB_PASSWORD for a local MySQL-compatible server.
 * Use the default application timeout and CELEMENTS_JDBC_POOL_TIMEOUT_MS=1000.
 */
public class DBCPConnectionProviderIT {

  @Test(timeout = 15000)
  public void test_configure_stalledGreetingTimesOut() throws Exception {
    try (var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      var provider = new DBCPConnectionProvider();
      var failure = assertThrows(HibernateException.class,
          () -> provider.configure(configuration(listener.getLocalPort()).getProperties()));
      Throwable cause = failure;
      while (cause.getCause() != null) {
        cause = cause.getCause();
      }
      assertTrue(cause.toString(), cause instanceof SocketTimeoutException);
    }
  }

  @Test(timeout = 30000)
  public void test_checkConnection_recoversAndAllowsLongApplicationRead() {
    var port = System.getenv("CELEMENTS_TEST_DB_PORT");
    assumeNotNull(port);
    var factory = configuration(Integer.parseInt(port)).buildSessionFactory();
    try {
      var store = new XWikiHibernateBaseStore() {
        @Override
        public SessionFactory getSessionFactory() {
          return factory;
        }
      };
      store.checkConnection();
      var provider = ((SessionFactoryImplementor) factory).getConnectionProvider();
      // Keep the original read error even if DBCP reports "Already closed" on invalidation.
      var failure = assertThrows(SQLException.class, () -> {
        try (var connection = provider.getConnection()) {
          DBCPConnectionProvider.usePoolTimeout(connection);
          try (var statement = connection.createStatement()) {
            statement.executeQuery("SELECT SLEEP(7)");
          }
        }
      });
      assertTrue(failure.getMessage(), failure.getCause() instanceof SocketTimeoutException);
      store.checkConnection();
      var application = factory.openSession();
      try {
        var result = application.createSQLQuery("SELECT SLEEP(6)").uniqueResult();
        assertEquals(0, ((Number) result).intValue());
      } finally {
        application.close();
      }
    } finally {
      factory.close();
    }
  }

  private Configuration configuration(int port) {
    var user = System.getenv().getOrDefault("CELEMENTS_TEST_DB_USER", "probe");
    var password = System.getenv().getOrDefault("CELEMENTS_TEST_DB_PASSWORD", "");
    return new Configuration()
        .setProperty("hibernate.dialect", "org.hibernate.dialect.MySQLDialect")
        .setProperty("hibernate.connection.url", "jdbc:mysql://127.0.0.1:" + port + "/?useSSL=false")
        .setProperty("hibernate.connection.username", user)
        .setProperty("hibernate.connection.password", password)
        .setProperty("hibernate.connection.driver_class", "com.mysql.jdbc.Driver")
        .setProperty("hibernate.connection.provider_class", DBCPConnectionProvider.class.getName())
        .setProperty("hibernate.dbcp.defaultAutoCommit", "false")
        .setProperty("hibernate.dbcp.ps.maxActive", "50")
        .setProperty("hibernate.dbcp.maxActive", "1")
        .setProperty("hibernate.dbcp.maxWait", "1000");
  }
}
