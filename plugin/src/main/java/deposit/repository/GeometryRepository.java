package deposit.repository;

import deposit.common.*;
import java.util.*;
import org.geotools.api.referencing.NoSuchAuthorityCodeException;
import org.geotools.referencing.CRS;
import org.neo4j.gis.spatial.*;
import org.neo4j.gis.spatial.index.*;
import org.neo4j.gis.spatial.rtree.NullListener;
import org.neo4j.graphdb.*;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.impl.coreapi.InternalTransaction;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/** Spatial operations participate exclusively in the caller's transaction. */
public final class GeometryRepository {
    private final Transaction tx;private final CoreRepository core;private final SpatialDatabaseService spatial;
    private final Map<String,EditableLayer> layers;private final ServerContext server;
    private final KernelTransaction kernel;
    private final IndexManager indexManager;
    private Map<Object,List<Node>> cloneLayers;
    private String cloneNamespace;
    public GeometryRepository(Transaction tx,CoreRepository core) {
        this.tx=tx;this.core=core;var internal=(InternalTransaction)tx;
        server=ServerContext.forDatabase(internal.getDatabaseId());
        indexManager=new IndexManager(server.database(),internal.securityContext());
        spatial=new SpatialDatabaseService(indexManager);
        kernel=internal.kernelTransaction();layers=server.state(kernel).geometryLayers;
    }
    public static String layerName(String ns,Object srid) {return "deposit_geometry_"+ns+"_"+(srid==null?"unknown":"srid_"+srid);}
    private void lock() {server.lockSpatial(kernel);}
    private EditableLayer layer(String name,Object srid,boolean create) {
        lock();if(layers.containsKey(name))return layers.get(name);
        var found=spatial.getLayer(tx,name,false);
        EditableLayer layer;
        if(found==null) {
            if(!create)throw new IllegalStateException("Missing geometry layer");
            layer=(EditableLayer)spatial.createLayer(tx,name,WKTGeometryEncoder.class,EditableLayerImpl.class,null,"wkt",null,null);
            server.storagePoint("geometry-layer");
            if(srid!=null)try {layer.setCoordinateReferenceSystem(tx,CRS.decode("EPSG:"+srid,true));}catch(NoSuchAuthorityCodeException e) {}catch(Exception e){throw new IllegalStateException("Cannot resolve geometry CRS",e);}
        } else {
            layer=(EditableLayer)found;
            if(!(layer.getGeometryEncoder() instanceof WKTGeometryEncoder encoder)||!"wkt:bbox".equals(encoder.getConfiguration()))throw new IllegalStateException("Conflicting geometry encoder");
            org.geotools.api.referencing.crs.CoordinateReferenceSystem expected=null;
            if(srid!=null)try{expected=CRS.decode("EPSG:"+srid,true);}catch(NoSuchAuthorityCodeException e){}catch(Exception e){throw new IllegalStateException(e);}
            var actual=layer.getCoordinateReferenceSystem(tx);
            if(expected==null?actual!=null:actual==null||!CRS.equalsIgnoreMetadata(expected,actual))throw new IllegalStateException("Conflicting geometry CRS");
        }
        layers.put(name,layer);return layer;
    }
    public Node geometry(Node descriptor) {var edge=descriptor.getSingleRelationship(RelationshipType.withName("HAS_GEOMETRY"),Direction.OUTGOING);return edge==null?null:edge.getEndNode();}
    public Map<String,Object> value(Node node) {return Json.map("wkt",node.getProperty("wkt"),"srid",node.getProperty("srid",null),"verticalSrid",node.getProperty("verticalSrid",null),"axisOrder",node.getProperty("axisOrder"),"dimensions",node.getProperty("dimensions"));}
    private EditableLayer verifyIndex(Node node) {
        var layer=layer(layerName((String)node.getProperty("namespaceId"),node.getProperty("srid",null)),node.getProperty("srid",null),false);
        long count=0;for(Node entry:layer.getIndex().getAllIndexedNodes(tx))if(entry.equals(node))count++;
        if(count!=1)throw new IllegalStateException("Invalid geometry membership");
        try {
            var bounds=new org.locationtech.jts.io.WKTReader().read((String)node.getProperty("wkt")).getEnvelopeInternal();
            double[] expected={bounds.getMinX(),bounds.getMinY(),bounds.getMaxX(),bounds.getMaxY()};
            if(!Arrays.equals(expected,(double[])node.getProperty("bbox")))throw new IllegalStateException("Stale geometry bounds");
        }catch(org.locationtech.jts.io.ParseException e){throw new IllegalStateException(e);}return layer;
    }
    private void removeIndex(Node node) {
        var layer=verifyIndex(node);
        layer.removeFromIndex(tx,node.getElementId());
        if(layer.getIndex().count(tx)==0)((SpatialIndexWriter)layer.getIndex()).clear(tx,new NullListener());
        layer.finalizeTransaction(tx);
        server.storagePoint("geometry-removal");
    }
    public boolean write(Node descriptor,Object normalized,String actor) {
        return writeRestored(descriptor,normalized,actor,null);
    }
    boolean writeVerified(Node descriptor,Object normalized,String actor) {
        return writeRestored(descriptor,normalized,actor,null,true);
    }
    public boolean writeRestored(Node descriptor,Object normalized,String actor,String restoredId) {
        return writeRestored(descriptor,normalized,actor,restoredId,false);
    }
    private boolean writeRestored(Node descriptor,Object normalized,String actor,String restoredId,boolean verified) {
        Node node=geometry(descriptor);
        if(cloneLayers!=null&&(node!=null||!cloneNamespace.equals(descriptor.getProperty("namespaceId"))))
            throw new IllegalStateException("Geometry batch requires fresh clone descriptors");
        if(node!=null&&Objects.equals(value(node),normalized)&&(restoredId==null||restoredId.equals(CoreRepository.id(node)))){verifyIndex(node);return false;}
        if(node!=null)removeIndex(node);
        if(normalized==null) {if(node==null)return false;descriptor.getSingleRelationship(RelationshipType.withName("HAS_GEOMETRY"),Direction.OUTGOING).delete();node.delete();return true;}
        var data=ValueCodec.map(normalized);
        if(node==null) {node=core.createRestored("DGeometry",(String)descriptor.getProperty("namespaceId"),actor,Map.of(),restoredId==null?UUID.randomUUID().toString():restoredId);descriptor.createRelationshipTo(node,RelationshipType.withName("HAS_GEOMETRY"));}
        else if(restoredId!=null&&!restoredId.equals(CoreRepository.id(node)))node.setProperty("id",restoredId);
        String type=verified?GeometryCodec.verifiedType((String)data.get("wkt")):GeometryCodec.validateMetadata(data);
        core.update(node,data,actor);node.setProperty("geometryType",type);node.removeProperty("bbox");server.storagePoint("geometry-update");
        if(cloneLayers!=null) {
            cloneLayers.computeIfAbsent(data.get("srid"),key->new ArrayList<>()).add(node);
            return true;
        }
        var layer=layer(layerName((String)descriptor.getProperty("namespaceId"),data.get("srid")),data.get("srid"),true);
        layer.add(tx,node);server.storagePoint("geometry-registration");layer.finalizeTransaction(tx);return true;
    }
    void beginCloneBatch(String namespace) {
        if(cloneLayers!=null)throw new IllegalStateException("Geometry batch already open");
        cloneNamespace=namespace;
        cloneLayers=new LinkedHashMap<>();
    }

    void finishCloneBatch() {
        for(var entry:cloneLayers.entrySet()) {
            kernel.assertOpen();
            Object srid=entry.getKey();
            String name=layerName(cloneNamespace,srid);
            EditableLayer stored=layer(name,srid,true);
            List<Node> nodes=entry.getValue();
            if(nodes.size()<3) {
                for(Node node:nodes)stored.add(tx,node);
                server.storagePoint("geometry-registration");
                stored.finalizeTransaction(tx);
                continue;
            }

            // Reopen over the stock layer node so the persisted encoder and layer classes stay standard.
            var batch=new CloneLayer();
            batch.initialize(tx,indexManager,name,stored.getLayerNode(tx),false);
            layers.put(name,batch);
            batch.addPreservingWkt(tx,nodes,kernel::assertOpen);
            server.storagePoint("geometry-registration");
            batch.finalizeTransaction(tx);
        }
        cloneLayers=null;
        cloneNamespace=null;
    }

    private static final class CloneLayer extends EditableLayerImpl {
        void addPreservingWkt(Transaction tx,List<Node> nodes,Runnable checkpoint) {
            if(getIndex().count(tx)!=0)throw new IllegalStateException("Clone spatial layer is not empty");
            // The pinned R-tree only uses its rebuild branch when the tree already has an entry.
            add(tx,nodes.getFirst());
            var encoder=getGeometryEncoder();
            List<Node> rest=nodes.subList(1,nodes.size());
            for(Node node:rest) {
                checkpoint.run();
                encoder.ensureIndexable(encoder.decodeGeometry(node),node);
                memorizeNodeMeta(node);
            }
            indexWriter.add(tx,rest);
            checkpoint.run();
        }
    }

    public void deleteLayers(String namespace) {
        lock();for(String name:spatial.getLayerNames(tx))if(name.startsWith("deposit_geometry_"+namespace+"_")) {spatial.deleteLayer(tx,name,new NullListener());layers.remove(name);}
    }
    public void rebuild(String namespace) {
        core.lockNamespace(namespace);
        for(Node node:core.nodes("DGeometry",Map.of("namespaceId",namespace)))removeIndex(node);
        deleteLayers(namespace);
        for(Node node:core.nodes("DGeometry",Map.of("namespaceId",namespace))) {
            GeometryCodec.normalize(value(node));node.removeProperty("bbox");var layer=layer(layerName(namespace,node.getProperty("srid",null)),node.getProperty("srid",null),true);layer.add(tx,node);layer.finalizeTransaction(tx);
        }
    }
}
