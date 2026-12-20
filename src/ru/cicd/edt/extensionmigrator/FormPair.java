package ru.cicd.edt.extensionmigrator;

import java.io.*;
import java.nio.charset.Charset;
import java.util.*;
import org.eclipse.core.resources.*;
import org.eclipse.core.runtime.*;

/** One workspace notification and one undo operation for the two projections of a form. */
record FormPair(Revision form,Revision base) {
    record Revision(IFile file,byte[] before,byte[] after) {
        static Revision capture(IFile file,String expected,String updated) throws Exception {
            byte[] raw=read(file);
            var charset=Charset.forName(file.getCharset());
            String actual=new String(raw,charset);
            if (!actual.replaceFirst("^\ufeff","").equals(expected.replaceFirst("^\ufeff","")))
                throw new IOException("Изменился файл "+file.getProjectRelativePath());
            String text=(actual.startsWith("\ufeff")?"\ufeff":"")+updated.replaceFirst("^\ufeff","");
            byte[] bytes=text.getBytes(charset);
            if (!new String(bytes,charset).equals(text)) throw new IOException("Потери при кодировании формы.");
            return new Revision(file,raw,bytes);
        }
        private static byte[] read(IFile file) throws Exception {
            if (!file.exists() || !file.isSynchronized(IResource.DEPTH_ZERO))
                throw new IOException("Обновите файл "+file.getProjectRelativePath());
            try(var in=file.getContents()) {return in.readAllBytes();}
        }
        void check(boolean reverse) throws Exception {
            if (!Arrays.equals(read(file),reverse?after:before))
                throw new IOException("Изменился файл "+file.getProjectRelativePath());
        }
        void write(boolean reverse) throws Exception {
            check(reverse);
            file.setContents(new ByteArrayInputStream(reverse?before:after),IResource.KEEP_HISTORY,null);
            check(!reverse);
        }
        void restore(boolean reverse) throws Exception {
            if (Arrays.equals(read(file),reverse?before:after)) write(!reverse);
            else check(reverse);
        }
    }

    void writePair(boolean reverse) throws Exception {
        for(var file:List.of(base,form)) {
            file.check(reverse);
            if (file.file.isReadOnly()) throw new IOException("Форма доступна только для чтения.");
        }
        try {
            base.write(reverse);
            form.write(reverse);
        } catch (Exception failure) {
            var errors=new ArrayList<String>();
            for(var file:List.of(form,base)) {
                try { file.restore(reverse); }
                catch(Exception ex) {errors.add(file.file.getProjectRelativePath().toString());}
            }
            if (!errors.isEmpty()) throw new IOException("Не удалось восстановить файлы: "+String.join(", ",errors),failure);
            throw failure;
        }
    }

    void commit(boolean reverse,IProgressMonitor monitor) throws CoreException {
        ResourcesPlugin.getWorkspace().run(progress->{
            try {
                if (progress.isCanceled()) throw new OperationCanceledException();
                writePair(reverse);
            } catch(Exception ex) {
                throw new CoreException(new Status(IStatus.ERROR,Activator.PLUGIN_ID,
                        "Запись формы не выполнена. "+ex.getMessage(),ex));
            }
        },form.file.getProject(),IWorkspace.AVOID_UPDATE,monitor);
    }
}
