package com.example.demo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.URI;
import java.time.Duration;
import java.util.Set;

@Configuration
class DynamoConfiguration {
    @Bean(destroyMethod = "close")
    DynamoDbClient dynamoDbClient(@Value("${DYNAMODB_LOCAL_ENDPOINT:}") String endpoint,
            @Value("${sharebalance.dynamodb.table}") String table,
            @Value("${AWS_REGION:us-east-1}") String region) {
        var builder = DynamoDbClient.builder().region(Region.of(region))
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(3)).socketTimeout(Duration.ofSeconds(8)));
        if (endpoint.isBlank()) return builder.build();

        URI local = URI.create(endpoint);
        if (!"http".equals(local.getScheme()) || local.getHost() == null ||
                !Set.of("127.0.0.1", "localhost", "[::1]", "dynamodb-local").contains(local.getHost())) {
            throw new IllegalArgumentException("DYNAMODB_LOCAL_ENDPOINT must point to a local DynamoDB instance");
        }
        var client = builder.endpointOverride(local)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        try {
            client.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(
                            AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                            AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                    .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build()));
        } catch (ResourceInUseException alreadyCreated) {
            // The persistent local table also survives application restarts.
        } catch (RuntimeException failure) {
            client.close();
            throw failure;
        }
        return client;
    }
}
