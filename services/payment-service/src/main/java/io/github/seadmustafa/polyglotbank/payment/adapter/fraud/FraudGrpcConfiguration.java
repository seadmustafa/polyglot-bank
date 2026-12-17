package io.github.seadmustafa.polyglotbank.payment.adapter.fraud;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcClientInterceptor;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class FraudGrpcConfiguration {

  /**
   * The channel to fraud-service. Each call is an observation: a client span that sends the
   * W3C traceparent in the gRPC metadata (ADR 0013), and the grpc.client.* timers.
   */
  @Bean(destroyMethod = "shutdownNow")
  ManagedChannel fraudChannel(
      @Value("${polyglot-bank.fraud.host}") String host,
      @Value("${polyglot-bank.fraud.port}") int port,
      ObjectProvider<ObservationRegistry> observations) {
    return ManagedChannelBuilder.forAddress(host, port)
        .usePlaintext()
        .intercept(
            new ObservationGrpcClientInterceptor(
                observations.getIfAvailable(() -> ObservationRegistry.NOOP)))
        .build();
  }
}
