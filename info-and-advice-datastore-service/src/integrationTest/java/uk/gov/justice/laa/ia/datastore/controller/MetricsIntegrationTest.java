package uk.gov.justice.laa.ia.datastore.controller;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import uk.gov.justice.laa.ia.datastore.utils.BaseIntegrationTest;

class MetricsIntegrationTest extends BaseIntegrationTest {

  @Test
  void whenUnauthenticated_thenReturnsPrometheusMetrics() throws Exception {
    mockMvc
        .perform(get("/metrics"))
        .andExpect(status().isOk())
        .andExpect(content().contentTypeCompatibleWith("text/plain"))
        .andExpect(content().string(containsString("# TYPE jvm_memory_used_bytes gauge")));
  }
}
