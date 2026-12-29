import java.nio.file.*;
import com.telamin.fluxtion.runtime.audit.*;
import com.telamin.fluxtion.runtime.audit.EventLogControlEvent.LogLevel;
import com.telamin.fluxtion.runtime.time.Clock;
public class LegacyTwoCalls {
 public static void main(String[] args) throws Exception {
  Clock clock = new Clock(); clock.init();
  try (var out=Files.newOutputStream(Path.of(args[0])); var writer=new BinaryLogWriter(out)) {
   var m=new EventLogManager(writer).binaryRecord(true).tracingOn(LogLevel.INFO);
   m.clock=clock; m.init(); Object n=new Object(); m.nodeRegistered(n,"DEMO");
   Object event=new Object(); m.eventReceived(event);
   m.nodeInvoked(n,"DEMO","onEvent",event);
   m.nodeInvoked(n,"DEMO","afterEvent",event);
   m.processingComplete();
  }
 }
}
