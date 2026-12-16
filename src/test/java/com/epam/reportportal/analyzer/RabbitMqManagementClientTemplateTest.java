package com.epam.reportportal.analyzer;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.rabbitmq.http.client.Client;
import com.rabbitmq.http.client.domain.VhostInfo;
import java.util.List;
import org.junit.jupiter.api.Test;

class RabbitMqManagementClientTemplateTest {

  private final Client client = mock(Client.class);

  @Test
  void existingVirtualHostIsNotCreated() {
    when(client.getVhosts()).thenReturn(List.of(vhost("analyzer")));

    new RabbitMqManagementClientTemplate(client, "analyzer");

    verify(client, never()).createVhost("analyzer");
  }

  @Test
  void missingVirtualHostIsCreated() {
    when(client.getVhosts()).thenReturn(List.of(vhost("/")));

    new RabbitMqManagementClientTemplate(client, "analyzer");

    verify(client).createVhost("analyzer");
  }

  private static VhostInfo vhost(String name) {
    VhostInfo vhost = new VhostInfo();
    vhost.setName(name);
    return vhost;
  }
}
