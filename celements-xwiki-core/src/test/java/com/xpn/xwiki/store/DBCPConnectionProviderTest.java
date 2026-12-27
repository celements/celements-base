package com.xpn.xwiki.store;

import static org.easymock.EasyMock.*;
import static org.junit.Assert.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.Executor;

import org.apache.commons.dbcp.DelegatingConnection;
import org.apache.commons.dbcp.PoolableConnection;
import org.junit.Test;

public class DBCPConnectionProviderTest {

  @Test
  public void test_setNetworkTimeout_unwrapsPoolAndStatementCache() throws SQLException {
    Connection physical = createMock(Connection.class);
    var pooled = new PoolableConnection(new DelegatingConnection(physical), null);
    physical.setNetworkTimeout(anyObject(Executor.class), eq(1234));

    replay(physical);
    DBCPConnectionProvider.setNetworkTimeout(new DelegatingConnection(pooled), 1234);
    verify(physical);
  }

  @Test
  public void test_setNetworkTimeout_discardsConnectionOnFailure() throws SQLException {
    Connection physical = createStrictMock(Connection.class);
    var failure = new SQLException("Timeout setup failed");
    physical.setNetworkTimeout(anyObject(Executor.class), eq(0));
    expectLastCall().andThrow(failure);
    physical.close();

    replay(physical);
    assertSame(failure, assertThrows(SQLException.class,
        () -> DBCPConnectionProvider.setNetworkTimeout(physical, 0)));
    verify(physical);
  }
}
