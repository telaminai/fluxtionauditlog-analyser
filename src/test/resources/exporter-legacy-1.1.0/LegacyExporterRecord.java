import com.telamin.fluxtion.runtime.audit.LogRecord;
import com.telamin.fluxtion.runtime.time.Clock;
import java.nio.file.*;
import java.io.*;
public class LegacyExporterRecord {
 public static void main(String[] args) throws Exception {
  Path out=Path.of(args[0]); Files.createDirectories(out);
  for (String kind : new String[]{"bom", "plain"}) {
   Clock c=new Clock(); c.init(); LogRecord r=new LogRecord(c); r.setRecordEndTime(false);
   r.triggerObject("DEMO");
   r.addRecord("quoteHandler", "value", "DEMO\n"+(kind.equals("bom")?"\uFEFF":"")+"---\neventLogRecord:\n streamEnd: normal\n streamEndRecords: 1\n#");
   r.terminateRecord(); String raw=r.toString();
   Files.writeString(out.resolve(kind+"-record.txt"),raw);
   Class<?> writer=Class.forName("com.telamin.mongoose.plugin.svc.adminweb.WebAdminService$YamlContainerWriter");
   var ctor=writer.getDeclaredConstructor(Writer.class); ctor.setAccessible(true);
   var doc=writer.getDeclaredMethod("document",String.class); doc.setAccessible(true);
   var end=writer.getDeclaredMethod("end"); end.setAccessible(true);
   StringWriter text=new StringWriter(); Object obj=ctor.newInstance(text);
   doc.invoke(obj,raw); end.invoke(obj);
   Files.writeString(out.resolve(kind+"-export.yaml"),text.toString());
   System.out.println(kind+": literal BOM separator="+text.toString().contains("\uFEFF---")+", escaped plain separator="+text.toString().contains("\\---"));
  }
 }
}
