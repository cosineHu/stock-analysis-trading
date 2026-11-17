import java.sql.*;
public class E {
  public static void main(String[] a) throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:55432/stock?stringtype=unspecified", "postgres", a[0])) {
      for (String t : new String[]{"watchlist_items","watchlists","watchlist_groups","user_config_values","push_subscriptions","auth_tokens","alerts"}) {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
          "SELECT count(*) FROM \"" + t + "\" x JOIN users u ON x.user_id=u.id WHERE u.username='p3test'")) {
          r.next(); long n = r.getLong(1);
          if (n > 0) System.out.println("RESIDUE " + t + "=" + n);
        } catch (Exception e) { /* 表结构无 user_id join 键则跳过 */ }
      }
      ResultSet rs = c.createStatement().executeQuery("SELECT count(*) FROM users WHERE username='p3test'");
      rs.next();
      System.out.println("users p3test=" + rs.getLong(1));
    }
  }
}
