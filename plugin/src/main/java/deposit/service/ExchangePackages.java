package deposit.service;

import deposit.common.*;
import deposit.repository.ExchangeRepository;
import deposit.repository.ExchangeRepository.Member;
import deposit.repository.ExchangeRepository.Stage;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import org.neo4j.values.storable.ByteArray;

/** Staging and immutable package grants shared by export, intake and import. */
final class ExchangePackages extends BaseService {
    static final String SOURCE="source-export", RECEIVING="receiving-upload";
    static final int MAX_BATCH_BYTES = 16 * ResourceFiles.CHUNK;
    private static final long RETENTION=ResourceFiles.LEASE, READER=15L*60*1000;
    private static final Set<String> MEMBERS=Set.of("manifest","graph","history");
    private final ResourceFiles files;
    private final ExchangeRepository stages;

    ExchangePackages(RequestContext c) {
        super(c);
        files=c.server.storage.files;
        stages=c.server.storage.exchange;
    }

    Map<String,Object> execute(String procedure,Map<String,Object> request) {
        try {
            return switch(procedure) {
                case "deposit.exchange.beginUpload" -> begin(request);
                case "deposit.exchange.uploadChunk" -> chunk(request);
                case "deposit.exchange.uploadBatch" -> batch(request);
                case "deposit.exchange.finishUpload" -> finish(request);
                case "deposit.exchange.abortUpload" -> abort(request);
                case "deposit.exchange.readChunk" -> read(request);
                case "deposit.exchange.discard" -> discard(request);
                default -> throw new IllegalArgumentException(procedure);
            };
        } catch(StorageAdmission.StoragePressureException failure) {
            throw ExceptionHandler.fail("LIMIT_EXCEEDED",failure.getMessage());
        } catch(ArithmeticException failure) {
            throw ExceptionHandler.fail("LIMIT_EXCEEDED","Exchange length is not representable");
        } catch(UncheckedIOException failure) {
            throw ExceptionHandler.fail("RESOURCE_CORRUPT","Unable to access staged Exchange data");
        } catch(IOException failure) {
            throw ExceptionHandler.fail("RESOURCE_CORRUPT","Unable to access staged Exchange data");
        }
    }

    static String relative(String id) {return "staging/exchange/"+id;}
    private long now(){return c.server.sessionTime();}
    private void checkpoint(){c.state.kernel.assertOpen();}
    private Path path(Stage stage,String name)throws IOException {return files.path(relative(stage.id())+"/"+name);}

    static void validateBegin(List<Object> arguments) {
        String kind=string(arguments.get(1));
        if(!(arguments.get(2) instanceof Map<?,?> raw))
            throw ExceptionHandler.fail("VALIDATION_FAILED","Exchange metadata must be a map");
        var metadata=ValueCodec.map(raw);
        if("zip".equals(kind) && metadata.isEmpty())return;
        if("zip".equals(kind) && metadata.keySet().equals(Set.of("bytes"))
                && integer(metadata.get("bytes"))>=0)return;
        if(kind.equals("snapshot") && metadata.keySet().equals(Set.of("includeHistory"))
                && metadata.get("includeHistory") instanceof Boolean)return;
        throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid Exchange input kind or metadata");
    }

    String writerScope(Object raw) {
        Stage stage=stages.stage(RequestContext.uuid(raw));
        if(stage==null || !c.actorId.equals(stage.actorId()) || stage.inputKind()==null)throw unavailable();
        return stage.scope();
    }

    Stage writer(Object raw,String scope,boolean abort) {
        return checkWriter(writerNode(raw,scope),abort);
    }

    private Stage writerNode(Object raw,String scope) {
        String id=RequestContext.uuid(raw);
        stages.requireSettled(id,c.server.operationalUnit(c.state.kernel));
        Stage stage=stages.stage(id);
        if(stage==null || !c.actorId.equals(stage.actorId())
                || stage.inputKind()==null || !scope.equals(stage.scope()))throw unavailable();
        return stage;
    }

    private Stage checkWriter(Stage stage,boolean abort) {
        String state=stage.state();
        if(!state.equals("uploading") && !(abort && state.equals("aborted"))
                || !abort && stage.expiresAt()<=now())
            throw ExceptionHandler.fail("UPLOAD_FENCED","Exchange writer is unavailable");
        UploadBinding.requireUpload(c,stage.id(),stage.writerBound());
        if(c.state.operationClaimed)c.checkSourceAuthorization=()->UploadBinding.requireUpload(c,stage.id(),stage.writerBound());
        if(!abort) {
            if(!Set.of("zip","snapshot").contains(stage.inputKind()))throw unavailable();
            for(var attempt:c.server.storage.operations.uploadAttempts(stage.id())) {
                if(!Objects.equals(c.operationId,attempt.key().id()) && UploadBinding.failedStep(c.server,attempt))
                    throw ExceptionHandler.fail("UPLOAD_FENCED","Exchange upload was interrupted. Start a new upload");
            }
        }
        return stage;
    }

    private void lockReceiving(String scope) {
        repo.lockActor(c.actorId);
        if(!"server".equals(scope)) {
            scoped("editor");
            if(!scope.equals(c.namespaceId))throw unavailable();
            repo.lockNamespace(scope);
            requireRole(scope,"editor");
        }
    }

    private Map<String,Object> begin(Map<String,Object> request)throws IOException {
        validateBegin(Arrays.asList(request.get("scope"),request.get("inputKind"),request.get("metadata")));
        String scope=c.actionScope;
        lockReceiving(scope);
        String kind=string(request.get("inputKind"));
        var metadata=ValueCodec.map(request.get("metadata"));
        Long length=metadata.containsKey("bytes") ? integer(metadata.get("bytes")) : null;
        long expires = now()+RETENTION;
        var stage=create(scope,"uploading",kind,Boolean.TRUE.equals(metadata.get("includeHistory")),
            expires,length==null ? 0L : length);
        UploadBinding.bindStaging(c,stage.id(),"zip".equals(kind) ? new UploadBinding.Archive(length) : null);
        stages.save(stage,unit(scope));
        return Json.map("uploadId",stage.id(),"expiresAt",expires,"bufferedBatchBytes",MAX_BATCH_BYTES);
    }

    private Stage create(String scope,String state,String kind,boolean history,long expiry,long bytes)throws IOException {
        String id=UUID.randomUUID().toString();
        String directory=relative(id);
        var intent=Json.map("phase","exchange-stage","actorId",c.actorId,"receiptScope",scope,"stagingPath",directory);
        var owner=c.server.storage.admission.acquire("exchange-stage",id,c.operationId,"exchange-stage",Map.of(files.root,bytes),intent);
        Path root=files.path(directory);
        boolean[] created={false},committed={false};
        c.state.afterCommit.add(()->committed[0]=true);
        c.state.release.add(()->{
            if(!committed[0]) {
                try {
                    if(created[0])files.deleteOwnedStagingTree(directory);
                    c.server.storage.admission.close(owner);
                } catch(IOException failure){c.server.storage.diagnostic="Exchange stage cleanup pending";}
            }
        });
        Files.createDirectories(root.getParent());
        Files.createDirectory(root);
        created[0]=true;
        return Stage.open(id,c.actorId,scope,state,owner.id,kind,history,c.state.operationClaimed && kind!=null,expiry);
    }

    private static byte[] decodeChunk(Object payload) {
        String encoded = string(payload);
        if(encoded.length()>4L*((ResourceFiles.MAX_CHUNK+2)/3))
            throw ExceptionHandler.fail("LIMIT_EXCEEDED","Exchange chunk exceeds limit");
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(encoded); }
        catch(IllegalArgumentException failure) { throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid Base64"); }
        if(bytes.length>ResourceFiles.MAX_CHUNK)
            throw ExceptionHandler.fail("LIMIT_EXCEEDED","Exchange chunk exceeds limit");
        return bytes;
    }

    private static byte[] batchBytes(Object payload) {
        if(!(payload instanceof ByteArray bytes))
            throw ExceptionHandler.fail("VALIDATION_FAILED","Exchange batch must contain bytes");
        if(bytes.intSize()>MAX_BATCH_BYTES)
            throw ExceptionHandler.fail("LIMIT_EXCEEDED","Exchange batch exceeds limit");
        // The staging writer may finish after the procedure returns and needs its own array.
        return bytes.asObjectCopy();
    }

    private Map<String,Object> chunk(Map<String,Object> request)throws IOException {
        String scope=c.actionScope;
        lockReceiving(scope);
        c.server.lockExchange(c.state.kernel,RequestContext.uuid(request.get("uploadId")));
        Stage stage=writerNode(request.get("uploadId"),scope);
        checkWriter(stage,false);
        String id=stage.id();
        var writer=UploadBinding.archive(c.server,id);
        if (writer!=null && writer.length!=null)
            c.fail("VALIDATION_FAILED","Declared ZIP length requires binary Exchange batches");
        String name=memberName(stage,request.get("member"));
        long offset=integer(request.get("offset"));
        if (Files.exists(bufferedDirectory(stage)))
            c.fail("VALIDATION_FAILED","Cannot mix buffered and checkpointed Exchange uploads");
        byte[] bytes=decodeChunk(request.get("bytesBase64"));
        Member member=stages.member(id,name);
        long previous=member==null?0L:member.size();
        boolean empty=bytes.length==0;
        if(offset!=previous || empty && (member!=null || !name.startsWith("resources/")))
            c.fail("VALIDATION_FAILED","Exchange member offset or chunk length is invalid");
        long next=Math.addExact(offset,bytes.length);

        var admission=c.server.storage.admission;
        var reservation=admission.acquire("exchange-write",UUID.randomUUID().toString(),c.operationId,"exchange-chunk",
            Map.of(files.root,(long)bytes.length,c.server.database().databaseLayout().getTransactionLogsDirectory(),65536L),Map.of());
        try {
            files.append(relative(id)+"/"+stagedFile(name),offset,bytes);
            stages.save(id,new Member(name,next,new byte[0],""),unit(scope));
        } finally {admission.close(reservation);}
        return Json.map("uploadId",id,"member",name,"nextOffset",next);
    }

    private Map<String,Object> batch(Map<String,Object> request)throws IOException {
        String scope=writerScope(request.get("uploadId"));
        lockReceiving(scope);
        String id=RequestContext.uuid(request.get("uploadId"));
        c.server.lockExchange(c.state.kernel,id);
        Stage stage=writer(request.get("uploadId"),scope,false);
        if (!stage.writerBound() || !UploadBinding.stagingOwnedBy(c,id))
            c.fail("UPLOAD_FENCED","Upload writer is unavailable. Begin a new upload at offset zero");
        String name=memberName(stage,request.get("member"));
        long offset=integer(request.get("offset"));
        var writer=UploadBinding.archive(c.server,id);
        byte[] bytes=batchBytes(request.get("bytes"));
        if (writer!=null && writer.length!=null)
            return queueZipBatch(stage,name,offset,bytes,writer);
        if (writer!=null && writer.channel!=null)
            return appendBatch(stage,name,offset,bytes,writer.channel.position(),true,null,writer);
        Path buffered=bufferedDirectory(stage);
        boolean buffering=Files.isDirectory(buffered);
        if (!buffering && (Files.exists(archive(stage)) || Files.exists(path(stage,"input"))))
            c.fail("VALIDATION_FAILED","Cannot mix buffered and checkpointed Exchange uploads");
        Path target=bufferedFile(stage,name);
        boolean exists=Files.exists(target);
        long previous=exists ? Files.size(target) : 0L;
        return appendBatch(stage,name,offset,bytes,previous,exists,target,writer);
    }

    private Map<String,Object> queueZipBatch(Stage stage,String name,long offset,byte[] bytes,
            UploadBinding.Archive writer)throws IOException {
        if(offset!=writer.accepted() || bytes.length==0)
            c.fail("VALIDATION_FAILED","Exchange member offset or batch length is invalid");
        long next=Math.addExact(offset,bytes.length);
        if(next>writer.length)c.fail("VALIDATION_FAILED","Exchange batch exceeds declared ZIP length");
        try {
            writer.awaitBatchSlot();
            checkpoint();
            if(writer.channel==null) {
                Files.createDirectories(bufferedDirectory(stage));
                writer.channel=FileChannel.open(archive(stage),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            }
            var storage=c.server.storage;
            writer.queue(storage,storage.admission.existing(stage.admissionId()),bytes);
        } catch(IOException failure) {
            UploadBinding.forgetStaging(c.server,stage.id());
            throw failure;
        }
        return Json.map("uploadId",stage.id(),"member",name,"nextOffset",next);
    }

    private Map<String,Object> appendBatch(Stage stage,String name,long offset,byte[] bytes,long previous,
            boolean exists,Path target,UploadBinding.Archive writer)throws IOException {
        if (offset!=previous || bytes.length==0 && (exists || !resource(name)))
            c.fail("VALIDATION_FAILED","Exchange member offset or batch length is invalid");
        long next=Math.addExact(offset,bytes.length);
        var admission=c.server.storage.admission;
        var owner=admission.existing(stage.admissionId());
        var growth=Map.of(files.root,(long)bytes.length);
        admission.grow(owner,growth);
        try {
            if (writer!=null && writer.channel!=null) {
                writer.append(bytes);
            } else {
                Files.createDirectories(bufferedDirectory(stage));
                Files.createDirectories(target.getParent());
                if (writer==null) {
                    try(var channel=FileChannel.open(target,StandardOpenOption.CREATE,StandardOpenOption.WRITE)) {
                        channel.position(offset);
                        writeBatch(channel,bytes);
                    }
                } else {
                    writer.channel=FileChannel.open(target,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
                    writer.channel.position(offset);
                    writer.append(bytes);
                }
            }
        } catch(IOException failure) {
            UploadBinding.forgetStaging(c.server,stage.id());
            throw failure;
        } finally {admission.release(owner,growth);}
        return Json.map("uploadId",stage.id(),"member",name,"nextOffset",next);
    }

    private static void writeBatch(FileChannel channel,byte[] bytes)throws IOException {
        var block=ByteBuffer.wrap(bytes);
        while(block.hasRemaining())channel.write(block);
    }

    private Path bufferedDirectory(Stage stage)throws IOException {
        return path(stage,"input/buffered");
    }

    private Path bufferedFile(Stage stage,String name)throws IOException {
        return name.equals("package") ? archive(stage) : path(stage,"input/buffered/"+name);
    }

    private static String memberName(Stage stage,Object raw) {
        String name=string(raw);
        if("zip".equals(stage.inputKind())) {
            if(name.equals("package"))return name;
        } else if(MEMBERS.contains(name) && (!name.equals("history") || Boolean.TRUE.equals(stage.includeHistory()))
                || resource(name))return name;
        throw ExceptionHandler.fail("VALIDATION_FAILED","Unsupported Exchange upload member");
    }
    private static boolean resource(String name){return name.matches("resources/[a-f0-9]{64}");}
    private static String stagedFile(String name){return name.equals("package")?"package.zip":"input/"+name;}

    private ExchangePackageCodec.StagedMember member(Stage stage,String name,boolean required)throws IOException {
        if (Files.isDirectory(bufferedDirectory(stage))) {
            Path file=bufferedFile(stage,name);
            if (Files.isRegularFile(file))
                return new ExchangePackageCodec.StagedMember(name,file,Files.size(file),null);
            if (required)throw malformed();
            return null;
        }
        Member member=stages.member(stage.id(),name);
        if(member==null) {
            if(required)throw malformed();
            return null;
        }
        return member(member,stage);
    }

    private Iterable<ExchangePackageCodec.StagedMember> resourceMembers(Stage stage) {
        return () -> new Iterator<>() {
            private Iterator<Member> page = Collections.emptyIterator();
            private String after = "resources/";
            private boolean exhausted;

            @Override public boolean hasNext() {
                if (!page.hasNext() && !exhausted) {
                    page = stages.resourceMembers(stage.id(), after).iterator();
                    exhausted = !page.hasNext();
                }
                return !exhausted;
            }

            @Override public ExchangePackageCodec.StagedMember next() {
                if (!hasNext()) throw new NoSuchElementException();
                var row = page.next();
                after = row.name();
                try { return member(row, stage); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            }
        };
    }

    private ExchangePackageCodec.StagedMember bufferedResource(Stage stage,Path file) {
        String name="resources/"+file.getFileName();
        try {
            if (!resource(name))throw new IOException("Invalid buffered resource member");
            return member(stage,name,true);
        } catch(IOException failure) {throw new UncheckedIOException(failure);}
    }

    private ExchangePackageCodec.StagedMember member(Member record,Stage stage)throws IOException {
        Path path=path(stage,stagedFile(record.name()));
        if(Files.size(path)!=record.size())throw new IOException("Staged Exchange member length differs");
        return new ExchangePackageCodec.StagedMember(record.name(),path,record.size(),null);
    }

    private Map<String,Object> finish(Map<String,Object> request)throws IOException {
        String scope=c.actionScope;
        lockReceiving(scope);
        c.server.lockExchange(c.state.kernel,RequestContext.uuid(request.get("uploadId")));
        Stage stage=writerNode(request.get("uploadId"),scope);
        checkWriter(stage,false);
        String id=stage.id();
        Path archive=path(stage,"package.zip");
        var finished=new ExchangeBudget(c,"exchange-finish");
        try {
            ExchangePackageCodec.ArchiveIdentity identity;
            UploadBinding.Archive sized=null;
            long drainNanos=0;
            if("zip".equals(stage.inputKind())) {
                var writer=UploadBinding.archive(c.server,id);
                if (writer!=null) {
                    if (writer.length!=null) {
                        long draining=System.nanoTime();
                        try {writer.awaitWrite();}
                        catch(IOException failure) {
                            UploadBinding.forgetStaging(c.server,id);
                            throw failure;
                        }
                        drainNanos=System.nanoTime()-draining;
                        checkpoint();
                        sized=writer;
                    }
                    writer.close();
                }
                var uploaded=member(stage,"package",true);
                if (writer!=null && writer.length!=null && uploaded.bytes()!=writer.length)
                    c.fail("VALIDATION_FAILED","Staged ZIP length differs from the declared length");
                identity=new ExchangePackageCodec.ArchiveIdentity(uploaded.bytes(),null);
            } else {
                Path directory=path(stage,"input/buffered/resources");
                try(var entries=Files.isDirectory(directory) ? Files.list(directory) : java.util.stream.Stream.<Path>empty()) {
                    Iterable<ExchangePackageCodec.StagedMember> blobs=Files.isDirectory(bufferedDirectory(stage))
                        ? ()->entries.map(file->bufferedResource(stage,file)).iterator()
                        : resourceMembers(stage);
                    ExchangePackageCodec.writeSnapshot(archive,member(stage,"manifest",true),member(stage,"graph",true),
                        member(stage,"history",false),blobs,stage.includeHistory(),finished,this::checkpoint);
                }
                identity=new ExchangePackageCodec.ArchiveIdentity(Files.size(archive),null);
            }
            return publish(stage,RECEIVING,false,finished,identity,sized,drainNanos);
        } catch(IOException|UncheckedIOException failure) {
            throw malformed();
        } finally {finished.close();}
    }

    private Map<String,Object> abort(Map<String,Object> request)throws IOException {
        String scope=c.actionScope;
        lockReceiving(scope);
        c.server.lockExchange(c.state.kernel,RequestContext.uuid(request.get("uploadId")));
        Stage stage=writer(request.get("uploadId"),scope,true);
        String id=stage.id();
        var writer=UploadBinding.archive(c.server,id);
        if (writer!=null)writer.close();
        if("uploading".equals(stage.state())) {
            long now=now();
            stages.save(stage.cleanup("aborted",now,now+RETENTION,false,false),unit(scope));
        }
        return Json.map("uploadId",id,"state","aborted");
    }

    Stage createExport()throws IOException {return create(c.namespaceId,"creating",null,false,Long.MAX_VALUE,0L);}
    Path archive(Stage stage)throws IOException {return path(stage,"package.zip");}
    Path content(Stage stage)throws IOException {return path(stage,"content");}
    static boolean cloneUpload(Stage stage,String grantKind) {
        return RECEIVING.equals(grantKind)&&"server".equals(stage.scope())&&"zip".equals(stage.inputKind());
    }

    Map<String,Object> publish(Stage stage,String kind,boolean history,ExportRecords.StorageBudget budget)throws IOException {
        return publish(stage,kind,history,budget,new ExchangePackageCodec.ArchiveIdentity(Files.size(archive(stage)),null),null,0);
    }
    private Map<String,Object> publish(Stage stage,String kind,boolean history,ExportRecords.StorageBudget budget,
            ExchangePackageCodec.ArchiveIdentity identity,UploadBinding.Archive sized,long drainNanos)throws IOException {
        Path archive=archive(stage);
        var resources=content(stage);
        long validating=System.nanoTime();
        long count=RECEIVING.equals(kind)
            ? ExchangePackageCodec.receive(archive,resources,budget,this::checkpoint,!cloneUpload(stage,kind))
            : ExchangePackageCodec.prepareExport(archive,resources,budget,this::checkpoint);
        long flushing=System.nanoTime();
        try(var channel=FileChannel.open(archive,StandardOpenOption.WRITE)){channel.force(true);}
        c.server.storagePoint("exchange-archive-flushed");
        if(sized!=null)sized.reportTiming(stage.id(),drainNanos,flushing-validating,System.nanoTime()-flushing);
        long expires=now()+RETENTION;
        String grant=UUID.randomUUID().toString();
        stages.save(stage.ready(grant,kind,history,identity.bytes(),identity.sha256(),expires,
            Math.addExact(expires,READER)),unit(stage.scope()));
        return Json.map("packageId",stage.id(),"grant",grant,"bytes",identity.bytes(),"sha256",identity.sha256(),"expiresAt",expires,"memberCount",count);
    }

    static Map<String,Object> source(Object raw) {
        var source=ValueCodec.map(raw);
        if(!source.keySet().equals(Set.of("packageId","grant")))
            throw ExceptionHandler.fail("VALIDATION_FAILED","Exchange source requires packageId and grant");
        return source;
    }

    Stage input(String id,String grant,String receivingScope,boolean acquiring,boolean pin) {
        if(pin)c.server.lockExchange(c.state.kernel,id);
        else stages.requireSettled(id,c.server.operationalUnit(c.state.kernel));
        Stage stage=access(id,grant);
        requireReadableKind(stage);
        authorize(stage,grant,"editor");
        if(!"ready".equals(stage.state()) || acquiring && stage.expiresAt()<=now())
            throw unavailable();
        String scope=stage.scope();
        if(RECEIVING.equals(stage.grantKind()) && !scope.equals(receivingScope))throw unavailable();
        return stage;
    }

    void authorizeResultSource(String id) {
        c.server.lockExchange(c.state.kernel,id);
        Stage stage=stages.stage(id);
        if(stage==null)throw unavailable();
        if(!SOURCE.equals(stage.grantKind())
                || !"ready".equals(stage.state())
                || stage.expiresAt()<=now())throw unavailable();
        authorize(stage,stage.grant(),"viewer");
    }

    boolean sourceExport(Stage stage) {return SOURCE.equals(stage.grantKind());}

    private Stage access(Object rawId,Object rawGrant) {
        Stage stage=stages.stage(RequestContext.uuid(rawId));
        if(stage==null || !c.actorId.equals(stage.actorId())
                || !(rawGrant instanceof String grant) || !grant.equals(stage.grant()))throw unavailable();
        return stage;
    }

    private void authorize(Stage stage,Object rawGrant,String receivingRole) {
        if(!c.actorId.equals(stage.actorId()) || !Objects.equals(rawGrant,stage.grant()))
            throw unavailable();
        String scope=stage.scope();
        if(scope.equals("server"))return;
        boolean source=SOURCE.equals(stage.grantKind());
        String required=source?(Boolean.TRUE.equals(stage.history())?"owner":"viewer"):receivingRole;
        String current=effectiveRole(scope);
        if(current==null || repo.namespace(scope)==null || rank(current)<rank(required))throw unavailable();
    }

    private Stage readStage(Map<String,Object> request) {
        c.server.lockExchange(c.state.kernel,RequestContext.uuid(request.get("packageId")));
        Stage stage=access(request.get("packageId"),request.get("grant"));
        requireReadableKind(stage);
        authorize(stage,request.get("grant"),"viewer");
        return stage;
    }

    private static void requireReadableKind(Stage stage) {
        if(SOURCE.equals(stage.grantKind()) && stage.inputKind()==null)return;
        if(RECEIVING.equals(stage.grantKind()) && ("zip".equals(stage.inputKind()) || "snapshot".equals(stage.inputKind())))return;
        throw unavailable();
    }

    private Map<String,Object> leaseBinding(Stage stage,long deadline,String nonce) {
        return Json.map("type","exchange-lease","packageId",stage.id(),"actorId",c.actorId,
            "scope",stage.scope(),"grant",stage.grant(),"expires",deadline,"nonce",nonce);
    }

    private record ReadLease(String id,long deadline) {}

    private ReadLease lease(Stage stage,Object raw,long offset) {
        long now=now();
        if(raw==null) {
            if(offset!=0)c.fail("VALIDATION_FAILED","An Exchange stream must start at offset zero");
            if(!"ready".equals(stage.state()) || now>=stage.expiresAt())throw unavailable();
            long deadline=now+READER;
            return new ReadLease(CursorCodec.encode(c,leaseBinding(stage,deadline,UUID.randomUUID().toString())),deadline);
        }
        String id=string(raw);
        if(id.length()>2048)throw unavailable();
        Map<String,Object> decoded;
        try {decoded=CursorCodec.decode(c,id,now);}
        catch(RuntimeException failure){throw unavailable();}
        if(!(decoded.get("expires") instanceof Long deadline) || deadline<=now
                || !(decoded.get("nonce") instanceof String nonce) || !leaseBinding(stage,deadline,nonce).equals(decoded)
                || !Set.of("ready","discarded").contains(stage.state()))throw unavailable();
        return new ReadLease(id,deadline);
    }

    private Map<String,Object> read(Map<String,Object> request)throws IOException {
        Stage stage=readStage(request);
        String member=string(request.get("member"));
        long offset=integer(request.get("offset")), requested=integer(request.get("length"));
        if(offset<0 || requested<1 || requested>ResourceFiles.MAX_CHUNK)c.fail("VALIDATION_FAILED","Invalid Exchange read range");
        Object suppliedLease=request.get("leaseId");
        ReadLease lease=lease(stage,suppliedLease,offset);
        Path path;
        long size;
        if(member.equals("package")) {
            path=archive(stage);
            size=stage.bytes();
        } else {
            if(!resource(member))throw unavailable();
            path=path(stage,"content/"+member.substring(10));
            if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw unavailable();
            size=Files.size(path);
        }
        if(offset>size)c.fail("VALIDATION_FAILED","Invalid Exchange read offset");
        var bytes=ByteBuffer.allocate((int)Math.min(requested,size-offset));
        try(var channel=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            if(channel.size()!=size)throw new IOException("Exchange member length differs");
            channel.position(offset);
            while(bytes.hasRemaining()) {
                checkpoint();
                if(now()>=lease.deadline())throw unavailable();
                if(channel.read(bytes)<0)throw new EOFException();
            }
        }
        if(now()>=lease.deadline())throw unavailable();
        var result=Json.map("offset",offset,"length",(long)bytes.capacity(),"bytesBase64",Base64.getEncoder().encodeToString(bytes.array()));
        if(suppliedLease==null) {
            result.put("leaseId",lease.id());
            result.put("leaseExpiresAt",lease.deadline());
            result.put("bytes",size);
        }
        return result;
    }

    private Map<String,Object> discard(Map<String,Object> request) {
        if(c.state.mutation||c.state.selection)c.fail("VALIDATION_FAILED","Exchange discard requires a separate transaction");
        c.state.mutation=true;
        repo.lockActor(c.actorId);
        c.server.lockExchange(c.state.kernel,RequestContext.uuid(request.get("packageId")));
        Stage stage=access(request.get("packageId"),request.get("grant"));
        authorize(stage,request.get("grant"),"viewer");
        if("ready".equals(stage.state())) {
            stages.save(stage.cleanup("discarded",Math.min(stage.cleanupAfter(),now()+READER),
                stage.removeAfter(),stage.inputCleanup(),stage.cleaned()),unit("server"));
        }
        return Json.map("packageId",stage.id(),"state","discarded");
    }

    private String unit(String scope) {
        var owner=scope.equals("server")?repo.find("User","id",c.actorId):repo.namespace(scope);
        if(owner==null)throw unavailable();
        return c.server.prepareWorkflowCommit(c,scope,owner);
    }

    private static RuntimeException unavailable() {
        return ExceptionHandler.fail("NOT_FOUND","Exchange package or upload is unavailable");
    }
    private static RuntimeException malformed() {
        return ExceptionHandler.fail("VALIDATION_FAILED","Exchange input is malformed, incomplete or inconsistent");
    }
}
