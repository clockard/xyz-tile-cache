package org.lockard.xyztilecache.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.lockard.xyztilecache.cache.UpstreamThrottle;
import org.lockard.xyztilecache.config.XyzConfiguration;

class HttpFetcherTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  private XyzConfiguration config;
  private HttpFetcher http;

  @BeforeEach
  void setUp() {
    config = new XyzConfiguration();
    config.getUpstream().setUserAgent("cache-ua");
    http = new HttpFetcher(config, new UpstreamThrottle(config));
    wireMock.stubFor(get(urlEqualTo("/x")).willReturn(aResponse().withBody("ok")));
  }

  private HttpRequest.Builder request() {
    return HttpRequest.newBuilder(URI.create(wireMock.baseUrl() + "/x")).GET();
  }

  @Test
  void send_addsTheCachesUserAgent() throws Exception {
    HttpResponse<String> r = http.send(request(), HttpResponse.BodyHandlers.ofString());

    assertThat(r.body()).isEqualTo("ok");
    wireMock.verify(
        getRequestedFor(urlEqualTo("/x")).withHeader("User-Agent", equalTo("cache-ua")));
  }

  @Test
  void send_keepsARequestsOwnUserAgent() throws Exception {
    http.send(
        HttpFetcher.request(URI.create(wireMock.baseUrl() + "/x"), "layer-ua").GET(),
        HttpResponse.BodyHandlers.discarding());

    wireMock.verify(
        getRequestedFor(urlEqualTo("/x")).withHeader("User-Agent", equalTo("layer-ua")));
  }

  @Test
  void send_refusesOfflineWithoutARequest() {
    config.setOffline(true);

    assertThatThrownBy(() -> http.send(request(), HttpResponse.BodyHandlers.discarding()))
        .isInstanceOf(HttpFetcher.OfflineException.class);
    assertThatThrownBy(() -> http.get(wireMock.baseUrl() + "/x"))
        .isInstanceOf(HttpFetcher.OfflineException.class);
    assertThat(wireMock.getAllServeEvents()).isEmpty();
  }
}
