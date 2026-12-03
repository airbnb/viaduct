package com.example.secondprocessor;

import graphql.ExecutionInput;
import graphql.execution.reactive.DelegatingSubscription;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.StandardLocation;
import org.dataloader.DataLoaderRegistry;
import org.reactivestreams.Subscription;

/**
 * Calls GraphQL Java methods whose signatures name org.dataloader and org.reactivestreams types.
 */
@SupportedAnnotationTypes("*")
public final class GraphQLJavaProcessor extends AbstractProcessor {
  static final String MARKER = "second-processor-ran.txt";

  private boolean ran;

  @Override
  public SourceVersion getSupportedSourceVersion() {
    return SourceVersion.latestSupported();
  }

  @Override
  public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
    if (ran) {
      return false;
    }
    ran = true;
    DataLoaderRegistry registry =
        ExecutionInput.newExecutionInput("{ __typename }").build().getDataLoaderRegistry();
    Subscription upstream =
        new DelegatingSubscription(new NoOpSubscription()).getUpstreamSubscription();
    try (Writer writer =
        processingEnv
            .getFiler()
            .createResource(StandardLocation.CLASS_OUTPUT, "", MARKER)
            .openWriter()) {
      writer.write(registry.getClass().getName() + "\n" + upstream.getClass().getName() + "\n");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return false;
  }

  private static final class NoOpSubscription implements Subscription {
    @Override
    public void request(long n) {}

    @Override
    public void cancel() {}
  }
}
