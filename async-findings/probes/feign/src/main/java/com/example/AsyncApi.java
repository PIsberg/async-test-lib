package com.example;

import feign.Headers;
import feign.Param;
import feign.RequestLine;
import java.util.concurrent.CompletableFuture;

public interface AsyncApi {
  @RequestLine("GET /echo/{id}?q={q}")
  @Headers("X-Id: {id}")
  CompletableFuture<String> get(@Param("id") String id, @Param("q") String q);

  @RequestLine("GET /flaky/{id}")
  @Headers("X-Id: {id}")
  CompletableFuture<String> flaky(@Param("id") String id);
}
