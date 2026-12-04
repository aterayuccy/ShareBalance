package com.example.demo.account;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static com.mongodb.client.model.Indexes.ascending;
import static com.mongodb.client.model.Updates.combine;
import static com.mongodb.client.model.Updates.inc;
import static com.mongodb.client.model.Updates.set;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoClientException;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.TransactionOptions;
import com.mongodb.WriteConcern;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReturnDocument;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Repository;

@Repository
public class MongoStore {
    public record Account(long id, String username, String passwordHash, long version) {}

    private static final TransactionOptions TRANSACTION = TransactionOptions.builder()
            .readPreference(ReadPreference.primary()).readConcern(ReadConcern.SNAPSHOT)
            .writeConcern(WriteConcern.MAJORITY).build();

    private final MongoClient client;
    private final MongoDatabase db;
    private final MongoCollection<Document> accounts;
    private final MongoCollection<Document> counters;
    final MongoCollection<Document> portfolios;
    final MongoCollection<Document> attempts;
    private volatile boolean initialized;

    public MongoStore(MongoClient client, MongoDatabase db) {
        this.client = client;
        this.db = db.withReadPreference(ReadPreference.primary());
        accounts = this.db.getCollection("accounts");
        portfolios = this.db.getCollection("portfolios");
        counters = this.db.getCollection("counters");
        attempts = this.db.getCollection("attempts");
    }

    void ensureReady() {
        if (initialized) return;
        synchronized (this) {
            if (initialized) return;
            Document server = db.runCommand(new Document("hello", 1));
            if (!server.containsKey("setName") && !"isdbgrid".equals(server.getString("msg"))) {
                throw new MongoClientException("Share Balance requires a MongoDB replica set or sharded cluster");
            }
            accounts.createIndex(ascending("usernameKey"), new IndexOptions().unique(true));
            portfolios.createIndex(new Document("ownerId", 1).append("savedAt", -1).append("_id", -1),
                    new IndexOptions().name("ownerId_savedAt_id"));
            portfolios.createIndex(ascending("ownerId"), new IndexOptions().name("legacy_owner")
                    .unique(true).partialFilterExpression(eq("legacy", true)));
            attempts.createIndex(ascending("expiresAt"), new IndexOptions().expireAfter(0L, TimeUnit.SECONDS));
            initialized = true;
        }
    }

    public void checkReady() {
        ensureReady();
        // An authenticated read still verifies database access after initialization.
        accounts.find().projection(new Document("_id", 1)).limit(1).first();
    }

    // Match SQLite NOCASE for both newly registered and imported usernames.
    static String usernameKey(String username) {
        StringBuilder key = new StringBuilder(username.length());
        for (char letter : username.toCharArray()) {
            key.append(letter >= 'A' && letter <= 'Z' ? (char)(letter + 32) : letter);
        }
        return key.toString();
    }

    static long number(Document doc, String field) {
        return doc.get(field, Number.class).longValue();
    }

    long allocate(ClientSession session, String counter) {
        var options = new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER);
        var increment = inc("seq", 1L);
        Document result = session == null
                ? counters.findOneAndUpdate(eq("_id", counter), increment, options)
                : counters.findOneAndUpdate(session, eq("_id", counter), increment, options);
        return number(result, "seq");
    }

    private static Account account(Document doc) {
        return doc == null ? null : new Account(number(doc, "_id"), doc.getString("username"),
                doc.getString("passwordHash"), number(doc, "version"));
    }

    private static ApiFailure staleAccount() { return new ApiFailure(401, "auth_required"); }

    private static RuntimeException translateUsernameConflict(MongoException e) {
        if (ErrorCategory.fromErrorCode(e.getCode()) == ErrorCategory.DUPLICATE_KEY) {
            return new ApiFailure(409, "username_taken");
        }
        return e;
    }

    private static Bson current(Account account) {
        return and(eq("_id", account.id()), eq("version", account.version()));
    }

    public Account findAccount(long id) {
        ensureReady();
        return account(accounts.find(eq("_id", id)).first());
    }

    public Account findUsername(String username) {
        ensureReady();
        return account(accounts.find(eq("usernameKey", usernameKey(username))).first());
    }

    public Account createAccount(String username, String hash) {
        ensureReady();
        long id = allocate(null, "ACCOUNT_ID");
        var doc = new Document("_id", id).append("username", username).append("usernameKey", usernameKey(username))
                .append("passwordHash", hash).append("version", 1L);
        try {
            accounts.insertOne(doc);
        } catch (MongoException e) {
            throw translateUsernameConflict(e);
        }
        return account(doc);
    }

    public Account renameAccount(Account account, String name) {
        ensureReady();
        try {
            var doc = accounts.findOneAndUpdate(and(current(account), eq("username", account.username())),
                    combine(set("username", name), set("usernameKey", usernameKey(name))),
                    new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
            if (doc == null) throw staleAccount();
            return account(doc);
        } catch (MongoException e) {
            throw translateUsernameConflict(e);
        }
    }

    public Account changePassword(Account account, String hash) {
        ensureReady();
        var doc = accounts.findOneAndUpdate(current(account), combine(set("passwordHash", hash), inc("version", 1L)),
                new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER));
        if (doc == null) throw staleAccount();
        return account(doc);
    }

    <T> T writePortfolio(Account account, Function<ClientSession, T> operation) {
        ensureReady();
        try (var session = client.startSession()) {
            return session.withTransaction(() -> {
                // A write on the owner, rather than a snapshot read, serializes portfolio changes
                // with concurrent account deletion and password changes.
                var owner = accounts.updateOne(session, current(account), inc("portfolioRevision", 1L));
                if (owner.getMatchedCount() == 0) throw staleAccount();
                return operation.apply(session);
            }, TRANSACTION);
        }
    }

    public void deleteAccount(Account account) {
        ensureReady();
        try (var session = client.startSession()) {
            session.withTransaction(() -> {
                var removed = accounts.deleteOne(session, and(current(account), eq("username", account.username())));
                if (removed.getDeletedCount() == 0) throw staleAccount();
                portfolios.deleteMany(session, eq("ownerId", account.id()));
                return null;
            }, TRANSACTION);
        }
    }
}
