
import java.sql.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class JdbcAccountRepository implements AccountRepository {

    // Identity map
    private final Map<String, Account> cache = new HashMap<>();

    public JdbcAccountRepository() {
        syncAccountCounter();
    }

    // Save account
    @Override
    public void save(Account account) {
        try (Connection conn = DatabaseConfig.getConnection()) {
            conn.setAutoCommit(false);

            try {
                upsertCustomer(conn, account.getCustomer());
                upsertAccount(conn, account);
                replaceTransactions(conn, account);

                conn.commit();
                cache.put(account.getAccountNumber(), account);

            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }

        } catch (SQLException e) {
            throw new RuntimeException("save() failed", e);
        }
    }

    // Find account by number
    @Override
    public Account findByNumber(String accountNumber)
            throws AccountNotFoundException {

        Account cached = cache.get(accountNumber);
        if (cached != null) return cached;

        String sql = "SELECT a.*, c.name AS c_name, c.email AS c_email "
                + "FROM account a JOIN customer c ON c.id = a.customer_id "
                + "WHERE a.account_number = ?";

        try (Connection conn = DatabaseConfig.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setString(1, accountNumber);

            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AccountNotFoundException(accountNumber);
                }

                Account acc = mapRow(conn, rs);
                cache.put(accountNumber, acc);
                return acc;
            }

        } catch (SQLException e) {
            throw new RuntimeException("findByNumber() failed", e);
        }
    }

    // Find all accounts
    @Override
    public List<Account> findAll() {

        List<Account> result = new ArrayList<>();

        String sql = "SELECT a.*, c.name AS c_name, c.email AS c_email "
                + "FROM account a JOIN customer c ON c.id = a.customer_id";

        try (Connection conn = DatabaseConfig.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {

            while (rs.next()) {
                Account acc = mapRow(conn, rs);
                cache.put(acc.getAccountNumber(), acc);
                result.add(acc);
            }

        } catch (SQLException e) {
            throw new RuntimeException("findAll() failed", e);
        }

        return result;
    }

    // Find accounts by customer
    @Override
    public List<Account> findByCustomer(String customerId) {

        List<Account> result = new ArrayList<>();

        String sql = "SELECT a.*, c.name AS c_name, c.email AS c_email "
                + "FROM account a JOIN customer c ON c.id = a.customer_id "
                + "WHERE a.customer_id = ?";

        try (Connection conn = DatabaseConfig.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setString(1, customerId);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Account acc = mapRow(conn, rs);
                    cache.put(acc.getAccountNumber(), acc);
                    result.add(acc);
                }
            }

        } catch (SQLException e) {
            throw new RuntimeException("findByCustomer() failed", e);
        }

        return result;
    }

    // Delete account
    @Override
    public void delete(String accountNumber) {

        try (Connection conn = DatabaseConfig.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "DELETE FROM account WHERE account_number = ?")) {

            ps.setString(1, accountNumber);
            ps.executeUpdate();
            cache.remove(accountNumber);

        } catch (SQLException e) {
            throw new RuntimeException("delete() failed", e);
        }
    }

    // Map database row to Account
    private Account mapRow(Connection conn, ResultSet rs)
            throws SQLException {

        String accountNumber = rs.getString("account_number");
        String customerId = rs.getString("customer_id");

        Customer customer = new Customer(
                customerId,
                rs.getString("c_name"),
                rs.getString("c_email"));

        AccountType type =
                AccountType.valueOf(rs.getString("account_type"));

        double balance = rs.getDouble("balance");

        double overdraft = rs.getObject("overdraft_limit") == null
                ? 0.0 : rs.getDouble("overdraft_limit");

        List<Transaction> txns =
                loadTransactions(conn, accountNumber);

        return Account.rehydrate(
                type, accountNumber, customer, balance, overdraft, txns);
    }

    // Load transaction history
    private List<Transaction> loadTransactions(
            Connection conn, String accountNumber) throws SQLException {

        List<Transaction> list = new ArrayList<>();

        String sql = "SELECT tx_type, amount, balance_after, "
                + "description, created_at "
                + "FROM transaction WHERE account_number = ? ORDER BY id";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setString(1, accountNumber);

            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {

                    list.add(new Transaction(
                            accountNumber,
                            TransactionType.valueOf(
                                    rs.getString("tx_type")),
                            rs.getDouble("amount"),
                            rs.getDouble("balance_after"),
                            rs.getString("description"),
                            rs.getTimestamp("created_at")
                                    .toLocalDateTime()));
                }
            }
        }

        return list;
    }

    // Insert or update customer
    private void upsertCustomer(Connection conn, Customer c)
            throws SQLException {

        String sql = "INSERT INTO customer (id, name, email) "
                + "VALUES (?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE "
                + "name = VALUES(name), email = VALUES(email)";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setString(1, c.getId());
            ps.setString(2, c.getName());
            ps.setString(3, c.getEmail());

            ps.executeUpdate();
        }
    }

    // Insert or update account
    private void upsertAccount(Connection conn, Account a)
            throws SQLException {

        double overdraft = (a instanceof CurrentAccount ca)
                ? ca.getOverdraftLimit() : 0.0;

        String sql = "INSERT INTO account "
                + "(account_number, customer_id, account_type, "
                + "balance, overdraft_limit) "
                + "VALUES (?, ?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE "
                + "customer_id = VALUES(customer_id), "
                + "account_type = VALUES(account_type), "
                + "balance = VALUES(balance), "
                + "overdraft_limit = VALUES(overdraft_limit)";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {

            ps.setString(1, a.getAccountNumber());
            ps.setString(2, a.getCustomer().getId());
            ps.setString(3, a.getType().name());
            ps.setDouble(4, a.getBalance());

            if (a.getType() == AccountType.SAVINGS) {
                ps.setNull(5, Types.DECIMAL);
            } else {
                ps.setDouble(5, overdraft);
            }

            ps.executeUpdate();
        }
    }

    // Replace transaction history
    private void replaceTransactions(Connection conn, Account a)
            throws SQLException {

        String deleteSql =
                "DELETE FROM transaction WHERE account_number = ?";

        try (PreparedStatement del = conn.prepareStatement(deleteSql)) {
            del.setString(1, a.getAccountNumber());
            del.executeUpdate();
        }

        String sql = "INSERT INTO transaction "
                + "(account_number, tx_type, amount, balance_after, "
                + "description, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {

            for (Transaction t : a.getTransactions()) {

                ps.setString(1, a.getAccountNumber());
                ps.setString(2, t.getType().name());
                ps.setDouble(3, t.getAmount());
                ps.setDouble(4, t.getBalanceAfter());
                ps.setString(5, t.getDescription());
                ps.setTimestamp(6,
                        Timestamp.valueOf(t.getTimestamp()));

                ps.addBatch();
            }

            ps.executeBatch();
        }
    }

    // Synchronize account counter
    private void syncAccountCounter() {

        try (Connection conn = DatabaseConfig.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT account_number FROM account")) {

            while (rs.next()) {
                Account.syncCounterFrom(rs.getString(1));
            }

        } catch (SQLException e) {
            System.err.println(
                    "Warning: could not sync account counter - "
                    + e.getMessage());
        }
    }
}
