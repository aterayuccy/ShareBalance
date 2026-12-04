package com.example.demo;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class MongoConfiguration {
    @Bean
    ConnectionString mongoConnection(@Value("${sharebalance.mongodb.uri}") String uri) {
        var connection = new ConnectionString(uri);
        if (connection.getDatabase() == null) {
            throw new IllegalArgumentException("MONGODB_URI must include the application database name");
        }
        return connection;
    }

    @Bean(destroyMethod = "close")
    MongoClient mongoClient(ConnectionString connection) {
        var settings = MongoClientSettings.builder()
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(4, TimeUnit.SECONDS))
                .applyConnectionString(connection)
                .build();
        return MongoClients.create(settings);
    }

    @Bean
    MongoDatabase mongoDatabase(MongoClient client, ConnectionString connection) {
        return client.getDatabase(connection.getDatabase());
    }
}
