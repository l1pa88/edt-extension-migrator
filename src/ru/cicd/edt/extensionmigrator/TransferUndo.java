package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.util.*;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.*;

/** Only versions written by this operation may be restored. No reset or clean. */
final class TransferUndo {
    record Version(byte[] before,byte[] after) {}
    final Map<IFile,Version> journal=new LinkedHashMap<>();
    final List<TaskUpdate.Draft> histories=new ArrayList<>();
    final IProject project;
    TransferUndo(IProject project) { this.project=project; }

    static byte[] read(IFile f) throws CoreException,IOException {
        if (!f.exists()) return null;
        if (f.isLinked(IResource.CHECK_ANCESTORS) || !f.isSynchronized(IResource.DEPTH_ZERO))
            throw new IOException("Недоступный или изменённый файл "+f.getProjectRelativePath());
        try(var stream=f.getContents()) {return stream.readAllBytes();}
    }
    Map<IFile,byte[]> snapshot() throws Exception {
        var result=new LinkedHashMap<IFile,byte[]>();
        for(String dir:List.of("src","DT-INF")) {
            var folder=project.getFolder(dir);
            if (!folder.exists()) continue;
            var files=new ArrayList<IFile>();
            folder.accept(r->{if (r instanceof IFile file) files.add(file);return true;});
            for(var file:files) result.put(file,read(file));
        }
        return result;
    }
    void adopted(Map<IFile,byte[]> before) throws Exception {
        var after=snapshot();
        var all=new LinkedHashSet<>(before.keySet());
        all.addAll(after.keySet());
        for(var file:all) record(file,before.get(file),after.get(file));
    }
    void record(IFile file,byte[] before,byte[] after) {
        if(Arrays.equals(before,after)) return;
        var prior=journal.get(file);
        journal.put(file,new Version(prior==null?before:prior.before,after));
    }

    static void ensure(byte[] expected,byte[] actual,String path) throws IOException {
        if (!Arrays.equals(expected,actual)) throw new IOException("После переноса изменён файл "+path+". Откат остановлен.");
    }

    private void check() throws Exception {
        for(var entry:journal.entrySet()) {
            IFile f=entry.getKey();
            ensure(entry.getValue().after,read(f),f.getProjectRelativePath().toString());
            if(f.exists() && f.isReadOnly()) throw new IOException("Файл только для чтения: "+f.getProjectRelativePath());
        }
    }

    void restore(IProgressMonitor monitor) throws Exception {
        check();
        ResourcesPlugin.getWorkspace().run(progress->{
            try {
                check();
                var files=new ArrayList<>(journal.keySet());
                Collections.reverse(files);
                for(IFile file:files) {
                    var v=journal.get(file);
                    ensure(v.after,read(file),file.getProjectRelativePath().toString());
                    if (v.before==null) file.delete(IResource.KEEP_HISTORY,null);
                    else if (file.exists()) file.setContents(new ByteArrayInputStream(v.before),IResource.KEEP_HISTORY,null);
                    else file.create(new ByteArrayInputStream(v.before),IResource.NONE,null);
                    journal.remove(file);
                }
            } catch(Exception ex) {
                throw new CoreException(new Status(IStatus.ERROR,Activator.PLUGIN_ID,"Ошибка отката: "+ex.getMessage(),ex));
            }
        },project,IWorkspace.AVOID_UPDATE,monitor);
        while(!histories.isEmpty()) {
            histories.get(histories.size()-1).undo();
            histories.remove(histories.size()-1);
        }
    }
}
