package io.github.rustlanglatam.grpcgateway.example;

import com.google.api.HttpBody;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;
import com.google.protobuf.util.FieldMaskUtil;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import io.github.rustlanglatam.grpcgateway.example.v1.Book;
import io.github.rustlanglatam.grpcgateway.example.v1.ChatMessage;
import io.github.rustlanglatam.grpcgateway.example.v1.CreateBookRequest;
import io.github.rustlanglatam.grpcgateway.example.v1.DownloadRequest;
import io.github.rustlanglatam.grpcgateway.example.v1.EchoMessage;
import io.github.rustlanglatam.grpcgateway.example.v1.GetBookRequest;
import io.github.rustlanglatam.grpcgateway.example.v1.LibraryServiceGrpc;
import io.github.rustlanglatam.grpcgateway.example.v1.ListBooksRequest;
import io.github.rustlanglatam.grpcgateway.example.v1.ListBooksResponse;
import io.github.rustlanglatam.grpcgateway.example.v1.UpdateBookRequest;
import io.github.rustlanglatam.grpcgateway.example.v1.UploadBooksResponse;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** In-memory library used by the examples and integration tests. */
public final class LibraryService extends LibraryServiceGrpc.LibraryServiceImplBase {

  private final Map<String, Book> books = new ConcurrentHashMap<>();

  public LibraryService() {
    put(Book.newBuilder().setName("shelves/1/books/1").setTitle("Dune").setAuthor("Frank Herbert")
        .setPageCount(412).setGenreValue(1).addTags("classic").build());
    put(Book.newBuilder().setName("shelves/1/books/2").setTitle("Cosmos").setAuthor("Carl Sagan")
        .setPageCount(396).setGenreValue(2).build());
  }

  private void put(Book book) {
    books.put(book.getName(), book);
  }

  private Book find(String name, StreamObserver<?> observer) {
    Book book = books.get(name);
    if (book == null) {
      com.google.rpc.Status status = com.google.rpc.Status.newBuilder()
          .setCode(Code.NOT_FOUND_VALUE)
          .setMessage("book " + name + " not found")
          .addDetails(Any.pack(ErrorInfo.newBuilder().setReason("BOOK_NOT_FOUND").setDomain("library.example")
              .putMetadata("name", name).build()))
          .build();
      observer.onError(StatusProto.toStatusRuntimeException(status));
    }
    return book;
  }

  @Override
  public void getBook(GetBookRequest request, StreamObserver<Book> observer) {
    Book book = find(request.getName(), observer);
    if (book != null) {
      observer.onNext(book);
      observer.onCompleted();
    }
  }

  @Override
  public void getBookTitle(GetBookRequest request, StreamObserver<Book> observer) {
    getBook(request, observer);
  }

  @Override
  public void createBook(CreateBookRequest request, StreamObserver<Book> observer) {
    if (request.getBook().getTitle().isEmpty()) {
      observer.onError(Status.INVALID_ARGUMENT.withDescription("title is required").asRuntimeException());
      return;
    }
    Book book = request.getBook().toBuilder()
        .setName(request.getParent() + "/books/" + (books.size() + 1)).build();
    put(book);
    observer.onNext(book);
    observer.onCompleted();
  }

  @Override
  public void updateBook(UpdateBookRequest request, StreamObserver<Book> observer) {
    Book existing = find(request.getBook().getName(), observer);
    if (existing != null) {
      Book.Builder builder = existing.toBuilder();
      if (request.hasUpdateMask()) {
        FieldMaskUtil.merge(request.getUpdateMask(), request.getBook(), builder,
            new FieldMaskUtil.MergeOptions().setReplaceRepeatedFields(true));
      } else {
        builder.mergeFrom(request.getBook());
      }
      Book updated = builder.build();
      put(updated);
      observer.onNext(updated);
      observer.onCompleted();
    }
  }

  @Override
  public void deleteBook(GetBookRequest request, StreamObserver<Empty> observer) {
    if (find(request.getName(), observer) != null) {
      books.remove(request.getName());
      observer.onNext(Empty.getDefaultInstance());
      observer.onCompleted();
    }
  }

  @Override
  public void archiveBook(GetBookRequest request, StreamObserver<Book> observer) {
    Book book = find(request.getName(), observer);
    if (book != null) {
      observer.onNext(book.toBuilder().addTags("archived").build());
      observer.onCompleted();
    }
  }

  @Override
  public void listBooks(ListBooksRequest request, StreamObserver<ListBooksResponse> observer) {
    observer.onNext(ListBooksResponse.newBuilder().addAllBooks(select(request)).build());
    observer.onCompleted();
  }

  @Override
  public void streamBooks(ListBooksRequest request, StreamObserver<Book> observer) {
    List<Book> selected = select(request);
    selected.forEach(observer::onNext);
    if (request.getParent().equals("shelves/broken")) {
      observer.onError(Status.DATA_LOSS.withDescription("shelf collapsed").asRuntimeException());
      return;
    }
    observer.onCompleted();
  }

  private List<Book> select(ListBooksRequest request) {
    return books.values().stream()
        .filter(b -> request.getParent().isEmpty() || request.getParent().equals("shelves/broken")
            || b.getName().startsWith(request.getParent() + "/"))
        .filter(b -> request.getGenresList().isEmpty() || request.getGenresList().contains(b.getGenre()))
        .sorted((x, y) -> x.getName().compareTo(y.getName()))
        .limit(request.getPageSize() > 0 ? request.getPageSize() : Long.MAX_VALUE)
        .toList();
  }

  @Override
  public StreamObserver<Book> uploadBooks(StreamObserver<UploadBooksResponse> observer) {
    AtomicInteger count = new AtomicInteger();
    return new StreamObserver<>() {
      @Override
      public void onNext(Book book) {
        count.incrementAndGet();
      }

      @Override
      public void onError(Throwable t) {
        // client cancelled; nothing to clean up
      }

      @Override
      public void onCompleted() {
        observer.onNext(UploadBooksResponse.newBuilder().setCount(count.get()).build());
        observer.onCompleted();
      }
    };
  }

  @Override
  public StreamObserver<ChatMessage> chat(StreamObserver<ChatMessage> observer) {
    return new StreamObserver<>() {
      @Override
      public void onNext(ChatMessage message) {
        observer.onNext(ChatMessage.newBuilder().setText(message.getText().toUpperCase()).build());
      }

      @Override
      public void onError(Throwable t) {
        // client cancelled; nothing to clean up
      }

      @Override
      public void onCompleted() {
        observer.onCompleted();
      }
    };
  }

  @Override
  public void download(DownloadRequest request, StreamObserver<HttpBody> observer) {
    for (String chunk : List.of("file " + request.getPath(), "second chunk")) {
      observer.onNext(HttpBody.newBuilder().setContentType("text/plain")
          .setData(ByteString.copyFrom(chunk, StandardCharsets.UTF_8)).build());
    }
    observer.onCompleted();
  }

  @Override
  public void echo(EchoMessage request, StreamObserver<EchoMessage> observer) {
    observer.onNext(request.toBuilder().putAllMetadata(MetadataInterceptor.current()).build());
    observer.onCompleted();
  }

  @Override
  public void hold(Empty request, StreamObserver<Empty> observer) {
    // Never answers: gRPC releases the call when the client cancels or the deadline expires.
  }

  @Override
  public void unannotated(EchoMessage request, StreamObserver<EchoMessage> observer) {
    observer.onNext(request);
    observer.onCompleted();
  }
}
