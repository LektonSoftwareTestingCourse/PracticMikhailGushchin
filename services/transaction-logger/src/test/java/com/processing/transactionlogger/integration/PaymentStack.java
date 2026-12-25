package com.processing.transactionlogger.integration;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;

// One stack for PaymentFlowIT. Start CMS first so Flyway applies V5.1 on an empty schema.
abstract class PaymentStack {
    private static final Path WIREMOCK_JAR = Path.of(URI.create(
            WireMockServer.class.getProtectionDomain().getCodeSource().getLocation().toString()));
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("db");

    @Container
    static final RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management")
            .withNetwork(NETWORK).withNetworkAliases("broker");

    @Container
    static final GenericContainer<?> wireMock = new GenericContainer<>("eclipse-temurin:21-jre-alpine")
            .withNetwork(NETWORK).withNetworkAliases("wiremock").withExposedPorts(8080)
            .withCopyFileToContainer(MountableFile.forHostPath(WIREMOCK_JAR), "/wiremock.jar")
            .withCopyFileToContainer(MountableFile.forClasspathResource("mappings"), "/stubs/mappings")
            .withCommand("java", "-XX:ActiveProcessorCount=2", "-Xmx128m", "-jar", "/wiremock.jar",
                    "--root-dir", "/stubs", "--disable-http2-plain")
            .waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> cards = service("card-management").dependsOn(postgres, rabbit);

    @Container
    static final GenericContainer<?> authorization = service("authorization")
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080").dependsOn(cards, wireMock);

    @Container
    static final GenericContainer<?> logger = service("transaction-logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true").dependsOn(cards);

    @Container
    static final GenericContainer<?> router = service("switch")
            .withEnv("MERCHANT_URL", "http://wiremock:8080")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080").dependsOn(authorization, logger);

    private static GenericContainer<?> service(String name) {
        Path jar = Path.of("..", name, "target", name + "-1.0.0.jar")
                .toAbsolutePath().normalize();

        return new GenericContainer<>("eclipse-temurin:21-jre-alpine")
                .withNetwork(NETWORK).withNetworkAliases(name).withExposedPorts(8080)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/service.jar")
                .withCommand("java", "-XX:ActiveProcessorCount=2", "-Xmx256m", "-jar", "/service.jar")
                .withEnv("SERVER_PORT", "8080")
                .withEnv("POSTGRES_HOST", "db")
                .withEnv("POSTGRES_DB", postgres.getDatabaseName())
                .withEnv("POSTGRES_USER", postgres.getUsername())
                .withEnv("POSTGRES_PASSWORD", postgres.getPassword())
                .withEnv("SPRING_RABBITMQ_HOST", "broker")
                .withEnv("SPRING_RABBITMQ_USERNAME", rabbit.getAdminUsername())
                .withEnv("SPRING_RABBITMQ_PASSWORD", rabbit.getAdminPassword())
                .waitingFor(Wait.forHttp("/actuator/health").withStartupTimeout(Duration.ofMinutes(2)));
    }

    static RestClient http(GenericContainer<?> service) {
        return RestClient.create("http://" + service.getHost() + ":" + service.getMappedPort(8080));
    }

    static JdbcTemplate database() {
        return new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    }

    static Connection connect() throws Exception {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbit.getHost());
        factory.setPort(rabbit.getAmqpPort());
        factory.setUsername(rabbit.getAdminUsername());
        factory.setPassword(rabbit.getAdminPassword());
        return factory.newConnection();
    }
}
