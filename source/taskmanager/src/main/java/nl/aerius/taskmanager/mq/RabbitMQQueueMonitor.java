/*
 * Copyright (c) Contributors to the project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see http://www.gnu.org/licenses/.
 */
package nl.aerius.taskmanager.mq;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.auth.BasicScheme;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.HttpClientConnectionManager;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import nl.aerius.taskmanager.client.configuration.ConnectionConfiguration;
import nl.aerius.taskmanager.domain.RabbitMQQueueStatus;

/**
 * RabbitMQ implementation to manage implementation specific part of the worker pool. This covers managing the total size of available workers and
 * informing the worker pool when a worker is finished.
 * <p>When the connection shuts down this pool manager will shutdown.
 */
class RabbitMQQueueMonitor {

  private static final Logger LOG = LoggerFactory.getLogger(RabbitMQQueueMonitor.class);

  private static final Timeout TIMEOUT = Timeout.ofSeconds(3);

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final ConnectionConfiguration configuration;
  private final CloseableHttpClient httpClient;
  private final HttpHost targetHost;
  private final HttpClientContext context;

  /**
   * Constructor.
   *
   * @param configuration Connection configuration
   */
  public RabbitMQQueueMonitor(final ConnectionConfiguration configuration) {
    this.configuration = configuration;
    httpClient = HttpClientBuilder.create()
        .setConnectionManager(getDefaultConnectionManager())
        .setDefaultRequestConfig(getDefaultRequestConfig())
        .build();
    targetHost = new HttpHost("http", configuration.getBrokerHost(), configuration.getBrokerManagementPort());
    // Generate BASIC scheme object and pre-emptively set the credentials (saves a roundtrip to figure out it should do so)
    final BasicScheme basicAuth = new BasicScheme();
    basicAuth.initPreemptive(new UsernamePasswordCredentials(configuration.getBrokerUsername(), configuration.getBrokerPassword().toCharArray()));

    context = HttpClientContext.create();
    context.resetAuthExchange(targetHost, basicAuth);
  }

  /**
   * Stops the worker pool.
   */
  public void shutdown() {
    close();
  }

  public void close() {
    try {
      httpClient.close();
    } catch (final IOException e) {
      LOG.trace("IOException on close httpclient", e);
    }
  }

  /**
   * Retrieves the status for all queues from the RabbitMQ admin api.
   */
  public Map<String, RabbitMQQueueStatus> getQueueStates() {
    final Map<String, RabbitMQQueueStatus> queueStates = new HashMap<>();

    try {
      final JsonNode jsonObject = getJsonResultFromApi("/api/queues");

      if (jsonObject instanceof final ArrayNode array) {

        for (int i = 0; i < array.size(); i++) {
          final JsonNode jsonNode = array.get(i);
          queueStates.put(getJsonString(jsonNode, "name"), getQueueStatus(jsonNode));
        }
      } else {
        LOG.error("Queue configuration from RabbitMQ admin json returned an unexpected value.");
      }
    } catch (final IOException e) {
      LOG.info("Error getting RabbitMQ status from admin api: {}", e.getMessage());
    }
    return queueStates;
  }

  private static RabbitMQQueueStatus getQueueStatus(final JsonNode jsonNode) {
    final int consumers = getJsonIntPrimitive(jsonNode, "consumers");
    final int mesages = getJsonIntPrimitive(jsonNode, "messages");
    final int unacknowledged = getJsonIntPrimitive(jsonNode, "messages_unacknowledged");

    return new RabbitMQQueueStatus(consumers, mesages, unacknowledged);
  }

  private static String getJsonString(final JsonNode jsonObject, final String key) {
    return jsonObject == null || !jsonObject.has(key) ? "" : jsonObject.get(key).asText();
  }

  private static int getJsonIntPrimitive(final JsonNode jsonObject, final String key) {
    return jsonObject == null || !jsonObject.has(key) ? 0 : jsonObject.get(key).intValue();
  }

  protected JsonNode getJsonResultFromApi(final String apiPath) throws IOException {
    final URI uri = URI.create("http://" + configuration.getBrokerHost() + ":" + configuration.getBrokerManagementPort() + apiPath);

    return httpClient.execute(targetHost, new HttpGet(uri), context, response -> {
      if (response.getCode() == HttpStatus.SC_OK) {
        try (final InputStreamReader is = new InputStreamReader(response.getEntity().getContent(), StandardCharsets.UTF_8)) {
          return objectMapper.readTree(is);
        }
      } else {
        throw new IOException(String.format("Status code wasn't 200 when retrieving json result. Status was: %d, %s",
            response.getCode(), response.getReasonPhrase()));
      }
    });
  }

  private static HttpClientConnectionManager getDefaultConnectionManager() {
    return PoolingHttpClientConnectionManagerBuilder.create()
        .setDefaultConnectionConfig(ConnectionConfig.custom()
            .setConnectTimeout(TIMEOUT)
            .setSocketTimeout(TIMEOUT)
            .build())
        .build();
  }

  private static RequestConfig getDefaultRequestConfig() {
    return RequestConfig.custom()
        .setConnectionRequestTimeout(TIMEOUT)
        .setResponseTimeout(TIMEOUT)
        .build();
  }
}
