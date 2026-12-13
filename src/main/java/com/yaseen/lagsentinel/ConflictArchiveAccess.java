package com.yaseen.lagsentinel;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipEntry;

/** Provider-aware read-only view: plain JAR, jar-in-jar/virtual Path, or development directory.
 * Never extracts files, resolves classes, follows directory symlinks or closes a borrowed file system.
 */
final class ConflictArchiveAccess implements AutoCloseable {
    private final Path root;
    private final FileSystem owned;
    private final String source;
    private final Map<String,Path> paths=new LinkedHashMap<>();
    private final Map<String,ZipEntry> entries=new LinkedHashMap<>();
    ConflictArchiveAccess(Path input,String source) throws IOException {
        this.source=source;
        if(Files.isDirectory(input)) {root=input;owned=null;}
        else {owned=FileSystems.newFileSystem(input,Map.of());root=owned.getPath("/");}
        try (var walk=Files.walk(root)) {
            Iterator<Path> it=walk.iterator();
            while(it.hasNext()) {
                Path p=it.next();if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))continue;
                if(entries.size()>=250_000)throw new IOException("archive_index_budget");
                String name=root.relativize(p).toString().replace('\\','/');
                ZipEntry e=new ZipEntry(name);e.setSize(Files.size(p));entries.put(name,e);paths.put(name,p);
            }
        }catch(Throwable t){if(owned!=null)owned.close();throw t;}
    }
    ZipEntry getEntry(String name){return entries.get(name);}
    Enumeration<? extends ZipEntry> entries(){return Collections.enumeration(entries.values());}
    InputStream getInputStream(ZipEntry e) throws IOException {
        Path p=paths.get(e.getName());if(p==null)throw new FileNotFoundException("archive_entry_missing");
        return Files.newInputStream(p);
    }
    String getName(){return source;}
    public void close() throws IOException {if(owned!=null)owned.close();}
}
