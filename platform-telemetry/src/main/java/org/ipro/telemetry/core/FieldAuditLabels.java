package org.ipro.telemetry.core;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;
import org.hibernate.Hibernate;
import org.hibernate.bytecode.enhance.spi.LazyPropertyInitializer;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.proxy.HibernateProxy;

/** Reads captured/loaded fields only. Never calls business getters, toString or Hibernate.getClass(proxy). */
final class FieldAuditLabels {
    private FieldAuditLabels() { }
    record Label(String code, String name, boolean codeTruncated, boolean nameTruncated) {
        Label(String code,String name){this(code,name,false,false);}
    }
    record Reference(String type, String id, String code, String name, boolean loaded,boolean codeTruncated,boolean nameTruncated) {
        Map<String,Object> json() {
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("type",type);result.put("id",id);result.put("code",code);result.put("name",name);result.put("loaded",loaded);
            result.put("codeTruncated",codeTruncated);result.put("nameTruncated",nameTruncated);
            return result;
        }
        String text() {
            if(name==null&&code==null)return type+"#"+id;
            String display=name==null?code:code==null||name.equals(code)||name.startsWith(code+" ")?name:code+" "+name;
            return display+" (#"+id+")";
        }
    }
    static Class<?> type(Object entity) {
        var lazy=HibernateProxy.extractLazyInitializer(entity);
        return lazy==null?entity.getClass():lazy.getPersistentClass();
    }
    static Object id(Object entity, SharedSessionContractImplementor session) {
        var lazy=HibernateProxy.extractLazyInitializer(entity);
        if(lazy!=null)return lazy.getInternalIdentifier();
        return session.getFactory().getMappingMetamodel().getEntityDescriptor(type(entity)).getIdentifier(entity,session);
    }
    static Map<String,Object> state(String[] names,Object[] values) {
        Map<String,Object> result=new LinkedHashMap<>();
        if(values!=null)for(int i=0;i<names.length;i++)result.put(names[i],values[i]);
        return result;
    }
    static Map<String,Object> loadedState(Object entity) {
        Map<String,Object> result=new LinkedHashMap<>();
        if(!Hibernate.isInitialized(entity))return result;
        var lazy=HibernateProxy.extractLazyInitializer(entity);
        Object target=lazy==null?entity:lazy.getImplementation();
        for(Class<?> current=type(entity);current!=null&&current!=Object.class;current=current.getSuperclass()) {
            for(Field field:current.getDeclaredFields()) {
                if(Modifier.isStatic(field.getModifiers())||field.isSynthetic()||!Hibernate.isPropertyInitialized(target,field.getName()))continue;
                try {field.setAccessible(true);result.putIfAbsent(field.getName(),field.get(target));}
                catch(ReflectiveOperationException|RuntimeException unavailable){ /* leave unavailable */ }
            }
        }
        return result;
    }
    static Label label(Class<?> type,Map<String,?> state) {
        state=safeState(state,3);
        String codePath="code",namePath="name";
        for(var annotation:type.getAnnotations())if(annotation.annotationType().getName().equals("org.ipro.metadata.annotation.RlsLabels")) {
            try {codePath=(String)annotation.annotationType().getMethod("code").invoke(annotation);namePath=(String)annotation.annotationType().getMethod("name").invoke(annotation);}
            catch(ReflectiveOperationException unavailable){return new Label(null,null);}
        }
        String code=labelScalar(path(state,codePath),"code"),name=labelScalar(path(state,namePath),"name");
        if(name==null)try {name=DeclaredNameBridge.declaredName(type,state);}
        catch(RuntimeException unavailable){ /* An optional name provider must not suppress audit. */ }
        return new Label(clip(code,200),clip(name,500),code!=null&&code.length()>200,name!=null&&name.length()>500);
    }
    /** A terminal loaded association is already a sanitized map; never invoke its display getter. */
    private static String labelScalar(Object value,String field) {
        if(value instanceof Map<?,?> map)value=map.get(field);
        return scalar(value,Integer.MAX_VALUE);
    }
    private static Map<String,Object> safeState(Map<String,?> state,int depth) {
        Map<String,Object> result=new LinkedHashMap<>();
        state.forEach((key,value)->{
            Object captured=null;
            if(!FieldAuditBridge.isRedacted(key)&&value!=LazyPropertyInitializer.UNFETCHED_PROPERTY) {
                if(scalar(value,500)!=null)captured=value;
                else if(depth>0 && value!=null && !(value instanceof java.util.Collection<?>) && Hibernate.isInitialized(value)) {
                    if(value instanceof Map<?,?> map){Map<String,Object> nested=new LinkedHashMap<>();map.forEach((k,v)->{if(k instanceof String s)nested.put(s,v);});captured=safeState(nested,depth-1);}
                    else if(!type(value).getName().startsWith("java."))captured=safeState(loadedState(value),depth-1);
                }
            }
            result.put(key,captured);
        });
        return java.util.Collections.unmodifiableMap(result);
    }
    private static Object path(Map<String,?> state,String path) {
        if(path==null||path.isEmpty())return null;
        Object value=state;
        for(String part:path.split("\\.")) {
            if(value instanceof Map<?,?> map)value=map.get(part);
            else {if(value==null||!Hibernate.isInitialized(value))return null;value=loadedState(value).get(part);}
            if(value==LazyPropertyInitializer.UNFETCHED_PROPERTY)return null;
        }
        return value;
    }
    static Reference reference(Object value,SharedSessionContractImplementor session) {
        if(value==null||value==LazyPropertyInitializer.UNFETCHED_PROPERTY)return null;
        var persister=session.getFactory().getMappingMetamodel().findEntityDescriptor(type(value));
        if(persister==null)return null;
        Object id=id(value,session);boolean loaded=Hibernate.isInitialized(value);
        Label label=loaded?label(type(value),loadedState(value)):new Label(null,null);
        return new Reference(type(value).getSimpleName(),scalar(id,100),label.code(),label.name(),loaded,label.codeTruncated(),label.nameTruncated());
    }
    record Value(String text,Map<String,Object> metadata) { }
    static Value value(Object value,Reference reference,boolean present,boolean masked,int limit) {
        Map<String,Object> metadata=new LinkedHashMap<>();String text=null,kind,type=null;
        if(!present)kind="ABSENT";
        else if(masked){kind="MASKED";text="***";}
        else if(value==LazyPropertyInitializer.UNFETCHED_PROPERTY){kind="UNAVAILABLE";metadata.put("reason","UNFETCHED");}
        else if(value==null)kind="NULL";
        else if(reference!=null){kind="REFERENCE";type=reference.type();text=reference.text();}
        else {
            text=scalar(value,Integer.MAX_VALUE);
            if(text==null){kind="UNAVAILABLE";metadata.put("reason","UNSUPPORTED_TYPE");}
            else kind=text.isEmpty()?"EMPTY":"SCALAR";
            if(value instanceof Enum<?>)type="ENUM";
            else if(value instanceof Number)type="NUMBER";
            else if(value instanceof Boolean)type="BOOLEAN";
            else if(value instanceof java.time.temporal.TemporalAccessor)type="TEMPORAL";
            else if(value instanceof java.util.UUID)type="UUID";
            else if(text!=null)type="STRING";
        }
        metadata.put("kind",kind);if(type!=null)metadata.put("type",type);
        boolean truncated=text!=null&&text.length()>limit;
        if(reference!=null)truncated|=reference.codeTruncated()||reference.nameTruncated();
        metadata.put("truncated",truncated);
        if(text!=null&&!masked&&reference==null)metadata.put("originalLength",text.length());
        // Keep the existing masked old/new display even for an absent INSERT/DELETE side.
        return new Value(masked?"***":clip(text,limit),java.util.Collections.unmodifiableMap(metadata));
    }
    static String scalar(Object value,int limit) {
        if(value instanceof Enum<?> item)return clip(item.name(),limit);
        if(value instanceof CharSequence||value instanceof Number||value instanceof Boolean||value instanceof Character
                ||value instanceof java.time.temporal.TemporalAccessor||value instanceof java.util.UUID)
            return clip(String.valueOf(value),limit);
        return null;
    }
    static String clip(String value,int limit){
        if(value==null||value.length()<=limit)return value;
        int end=limit-3;
        if(end>0&&Character.isHighSurrogate(value.charAt(end-1)))end--;
        return value.substring(0,end)+"...";
    }
}
