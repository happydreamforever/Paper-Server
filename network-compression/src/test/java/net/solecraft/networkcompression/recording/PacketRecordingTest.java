package net.solecraft.networkcompression.recording;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.*;
import java.io.*;
import static org.junit.jupiter.api.Assertions.*;
class PacketRecordingTest {
 @TempDir Path directory;
 @Test void disabledCreatesNothing() throws Exception {
  var channel = new EmbeddedChannel(); var bytes = Unpooled.wrappedBuffer(new byte[]{1});
  try { PacketRecording.capture(channel, false, directory, "raw", "s2c", "test", bytes);
   try(var files=Files.list(directory)){assertEquals(0,files.count());}
  } finally { bytes.release(); channel.finishAndReleaseAll(); }
 }
 @Test void chunkSizedBurstIsQueuedWithoutDrops() throws Exception {
  var channel = new EmbeddedChannel(); var body = Unpooled.wrappedBuffer(new byte[40_000]);
  try { for (int i = 0; i < 300; i++) PacketRecording.capture(channel, true, directory, "original_packet_with_id", "s2c", "chunk", body); }
  finally { body.release(); channel.finishAndReleaseAll(); }
  Path file = null;
  for (int i = 0; i < 400 && file == null; i++) {
   try (var files = Files.list(directory)) { file = files.filter(f -> f.toString().endsWith(".scpr.txt")).findFirst().orElse(null); }
   if (file == null) Thread.sleep(25);
  }
  assertNotNull(file, "capture worker must drain and close on disconnect");
  assertTrue(Files.readString(file).contains("dropped_records=0"), Files.readString(file));
 }
 @Test void preservesBytesAndIndicesAndClosesFile() throws Exception {
  var channel = new EmbeddedChannel(); var bytes = Unpooled.wrappedBuffer(new byte[]{9,1,2,3}); bytes.readerIndex(1);
  try { PacketRecording.capture(channel, true, directory, "aggregate_raw", "s2c", "test", bytes);
   assertEquals(1,bytes.readerIndex()); assertEquals(1,bytes.refCnt());
   var oversized=Unpooled.buffer(2*1024*1024+1).writeZero(2*1024*1024+1);
   try { PacketRecording.capture(channel,true,directory,"raw","s2c","oversized",oversized); }
   finally { oversized.release(); }
  } finally { bytes.release(); channel.finishAndReleaseAll(); }
  Path file=null;
  for(int i=0;i<200;i++){
   try(var files=Files.list(directory)){file=files.filter(f->f.toString().endsWith(".scpr.txt")).findFirst().orElse(null);}
   // On Windows the summary file can be listed before its text has been written.
   if(file!=null&&Files.readString(file).contains("dropped_records="))break; Thread.sleep(25);
  }
  assertNotNull(file,"capture worker must drain and close on disconnect");
  assertTrue(Files.readString(file).contains("dropped_records=1"));
  try(var in=new DataInputStream(Files.newInputStream(Path.of(file.toString().replace(".txt",""))))){
   assertEquals("SCPR",new String(in.readNBytes(4),java.nio.charset.StandardCharsets.US_ASCII)); assertEquals(1,in.readInt());
   int length=in.readInt(); assertTrue(length>3); assertTrue(in.readLong()>=0);
   assertEquals("aggregate_raw",in.readUTF()); assertEquals("s2c",in.readUTF()); assertEquals("test",in.readUTF());
   assertEquals(3,in.readInt()); assertArrayEquals(new byte[]{1,2,3},in.readNBytes(3)); assertEquals(-1,in.read());
  }
 }
}
