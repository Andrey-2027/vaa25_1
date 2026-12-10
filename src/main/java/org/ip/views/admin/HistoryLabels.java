package org.ip.views.admin;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import jakarta.persistence.EntityManagerFactory;
import org.ipro.metadata.annotation.EntityMetadata;
import org.ipro.metadata.annotation.FieldMetadata;
import org.ipro.metadata.annotation.TableSectionMetadata;

/** Cached declaration labels only. Never evaluates entity getters or reads business records. */
final class HistoryLabels {
    private final Map<String,String> entities=new LinkedHashMap<>();
    private final Map<String,Map<String,String>> fields=new LinkedHashMap<>();
    private final Map<String,Map<String,String>> sections=new LinkedHashMap<>();
    private final Map<String,Map<String,Integer>> sectionOrders=new LinkedHashMap<>();
    private final Map<String,Map<String,String>> plainFields=new LinkedHashMap<>();
    private final Map<String,Set<String>> serviceFields=new LinkedHashMap<>();
    static HistoryLabels from(EntityManagerFactory factory){
        var result=new HistoryLabels();
        for(var entity:factory.getMetamodel().getEntities()){
            Class<?> type=entity.getJavaType();String key=type.getSimpleName();
            var metadata=type.getAnnotation(EntityMetadata.class);var section=type.getAnnotation(TableSectionMetadata.class);
            String title=metadata==null?section==null?key:section.title():metadata.listFormTitle();
            if(title==null||title.isBlank())title=key;
            result.entities.put(key,title);result.entities.putIfAbsent(entity.getName(),title);
            String parent=section==null?key:section.parentEntity().getSimpleName();
            if(section!=null)result.sections.computeIfAbsent(parent,k->new LinkedHashMap<>())
                .put(key,section.title().isBlank()?key:section.title());
            if(section!=null)result.sectionOrders.computeIfAbsent(parent,k->new LinkedHashMap<>()).put(key,section.order());
            var labels=result.fields.computeIfAbsent(parent,k->new LinkedHashMap<>());
            for(Class<?> c=type;c!=null&&c!=Object.class;c=c.getSuperclass())for(var field:c.getDeclaredFields()){
                String path=section==null?field.getName():key+"."+field.getName();
                if(field.isAnnotationPresent(jakarta.persistence.Id.class)||field.isAnnotationPresent(jakarta.persistence.Version.class)
                        ||field.isAnnotationPresent(org.springframework.data.annotation.CreatedDate.class)
                        ||field.isAnnotationPresent(org.springframework.data.annotation.LastModifiedDate.class)
                        ||field.isAnnotationPresent(org.springframework.data.annotation.CreatedBy.class)
                        ||field.isAnnotationPresent(org.springframework.data.annotation.LastModifiedBy.class))
                    result.serviceFields.computeIfAbsent(parent,k->new LinkedHashSet<>()).add(path);
                var declaration=field.getAnnotation(FieldMetadata.class);
                if(declaration==null||section!=null&&field.getName().equals(section.parentField()))continue;
                String label=declaration.label().isBlank()?field.getName():declaration.label();
                labels.putIfAbsent(path,section==null?label:title+" — "+label);
                result.plainFields.computeIfAbsent(parent,k->new LinkedHashMap<>()).putIfAbsent(path,label);
            }
        }
        return result;
    }
    String entity(String key){return key==null?"":entities.getOrDefault(key,key);}
    String section(String entity,String path){return sections.getOrDefault(entity,Map.of()).getOrDefault(path,path);}
    int sectionOrder(String entity,String path){return sectionOrders.getOrDefault(entity,Map.of()).getOrDefault(path,Integer.MAX_VALUE);}
    boolean knownSection(String entity,String path){return sections.getOrDefault(entity,Map.of()).containsKey(path);}
    String detailField(String entity,String path){return plainFields.getOrDefault(entity,Map.of()).getOrDefault(path,path.substring(path.lastIndexOf('.')+1));}
    boolean serviceField(String entity,String path){
        return serviceFields.getOrDefault(entity,Set.of()).contains(path)
            ||Set.of("id","version","createdAt","modifiedAt","createdBy","modifiedBy").contains(path.substring(path.lastIndexOf('.')+1));
    }
    Map<String,String> fields(String entity){
        if(entity!=null)return Map.copyOf(fields.getOrDefault(entity,Map.of()));
        var all=new LinkedHashMap<String,String>();fields.values().forEach(m->m.forEach(all::putIfAbsent));return Map.copyOf(all);
    }
    String field(String entity,String path){
        if(entity!=null)return fields.getOrDefault(entity,Map.of()).getOrDefault(path,path);
        for(var labels:fields.values())if(labels.containsKey(path))return labels.get(path);
        return path;
    }
    Set<String> matchingEntities(String text){
        if(text==null||text.isBlank())return Set.of();
        var keys=new LinkedHashSet<String>();String needle=text.toLowerCase(java.util.Locale.ROOT);
        entities.forEach((key,label)->{if(label.toLowerCase(java.util.Locale.ROOT).contains(needle))keys.add(key);});return Set.copyOf(keys);
    }
}
