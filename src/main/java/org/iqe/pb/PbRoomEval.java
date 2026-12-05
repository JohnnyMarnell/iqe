package org.iqe.pb;

import java.util.*;
import java.nio.file.*;
/**
 * Which library patterns suit a given room?
 *
 * Runs every 2D/3D and sound-reactive pattern in the catalog on a venue's real
 * fixture positions (read from an .lxp's model) for ten seconds with a
 * synthetic beat, and prints a table: how bright (mean), how much of the room
 * is lit (lit), how different the lights are from each other (spatial), how
 * much a light changes frame to frame (temporal — high is flicker), how
 * saturated, and the VM cost per frame. Sort and pick; that is how
 * venues/hexhouse_pixelblaze.py was chosen.
 *
 *   just pb-room-eval venues/hexhouse.structure.lxp
 */
public final class PbRoomEval {
  public static void main(String[] a) throws Exception {
    if (a.length < 1 || a[0].startsWith("-")) { System.out.println("usage: PbRoomEval <project.lxp>   (prints name|dims|audio|mean|lit|spatial|temporal|sat|ops|err)"); return; }
    // hexhouse plan positions (x, z) from the structure file
    String js = new String(Files.readAllBytes(Paths.get(a[0])));
    com.google.gson.JsonObject o = new com.google.gson.Gson().fromJson(js, com.google.gson.JsonObject.class);
    List<float[]> pts = new ArrayList<>();
    for (com.google.gson.JsonElement f : o.getAsJsonObject("model").getAsJsonArray("fixtures")) {
      com.google.gson.JsonObject p = f.getAsJsonObject().getAsJsonObject("parameters");
      int n = p.has("profile") && p.get("profile").getAsString().contains("panel") ? 8 : 1;
      for (int i = 0; i < n; i++) pts.add(new float[]{p.get("x").getAsFloat() + (i%4-1.5f)*6, p.get("z").getAsFloat() + (i/4-0.5f)*6});
    }
    int n = pts.size(); float[][] map = new float[n][2];
    float xmin=1e9f,xmax=-1e9f,zmin=1e9f,zmax=-1e9f; for (float[] p: pts){xmin=Math.min(xmin,p[0]);xmax=Math.max(xmax,p[0]);zmin=Math.min(zmin,p[1]);zmax=Math.max(zmax,p[1]);}
    for (int i=0;i<n;i++){map[i][0]=(pts.get(i)[0]-xmin)/(xmax-xmin);map[i][1]=(pts.get(i)[1]-zmin)/(zmax-zmin);}
    PbCatalog cat = PbCatalog.load();
    System.out.println("name|dims|audio|mean|lit|spatial|temporal|sat|ops|err");
    for (PbCatalog.Entry e : cat.all()) {
      if (!(e.is2D()||e.is3D()) && !e.reactsToAudio) continue;
      PbEngine en = new PbEngine(n); en.setPixelMap(map);
      try { if (!en.load(cat.program(e))) { System.out.println(e.name+"|||||||||LOADFAIL "+en.getError()); continue; } } catch (Throwable t) { System.out.println(e.name+"|||||||||"+t); continue; }
      int[] fr = new int[n]; int[] prev = new int[n]; float[] bins = new float[32];
      double mean=0, lit=0, spatial=0, temporal=0, sat=0; int frames=600; long ops=0;
      for (int f=0; f<frames; f++) {
        double t = f/60.0; double beat = Math.pow(1 - (t*116/60.0)%1.0, 3);
        for (int b=0;b<32;b++) bins[b] = (float)((b<6? 0.5*beat : 0.12*(0.5+0.5*Math.sin(t*3+b))) * (0.6+0.4*Math.sin(t*0.7+b*0.3)));
        double s=0,mx=0; for (float v: bins){s+=v; mx=Math.max(mx,v);}
        en.setFrequencyData(bins); en.setAudioSummary(s/32, 100, mx);
        en.renderFrame(1000 + f*16.667, fr);
        ops += en.getLastFrameOps();
        if (f < 120) { System.arraycopy(fr,0,prev,0,n); continue; }
        double m=0, m2=0; int l=0; double d=0, sa=0;
        for (int i=0;i<n;i++){ int c=fr[i]; int r=(c>>16)&255,g=(c>>8)&255,b=c&255; double v=Math.max(r,Math.max(g,b))/255.0; int mn=Math.min(r,Math.min(g,b)); m+=v; m2+=v*v; if(v>0.08)l++; sa += v>0?1-mn/(255.0*v):0;
          int pc=prev[i]; d+= (Math.abs(r-((pc>>16)&255))+Math.abs(g-((pc>>8)&255))+Math.abs(b-(pc&255)))/765.0; }
        m/=n; mean+=m; lit+=l/(double)n; spatial+=Math.sqrt(Math.max(0,m2/n-m*m)); temporal+=d/n; sat+=sa/n;
        System.arraycopy(fr,0,prev,0,n);
      }
      int k=frames-120;
      System.out.printf("%s|%s|%s|%.2f|%.2f|%.2f|%.3f|%.2f|%d|%s%n", e.name, String.join("/",e.dimensions), e.reactsToAudio?"A":"-", mean/k, lit/k, spatial/k, temporal/k, sat/k, ops/frames, en.getError()==null?"":en.getError());
    }
  }
}
