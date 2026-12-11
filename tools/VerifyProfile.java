// SPDX-License-Identifier: GPL-3.0-only
package com.nguoiquanli.fbbg;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/** Desktop check against the supplied base.apk, without loading Facebook or Android classes. */
public class VerifyProfile {
  public static void main(String[] args) throws Exception {
    Properties p = new Properties();
    try (InputStream in = new FileInputStream(args[1])) {
      p.load(in);
    }
    int count = 0;
    try (ZipFile apk = new ZipFile(args[0])) {
      for (ZipEntry e : Collections.list(apk.entries())) {
        if (!e.getName().matches("classes(?:[0-9]+)?\\.dex")) continue;
        if (!Long.toString(e.getCrc()).equals(p.getProperty("crc." + e.getName())))
          throw new AssertionError(e.getName());
        count++;
      }
    }
    if (count != p.stringPropertyNames().stream().filter(k -> k.startsWith("crc.")).count())
      throw new AssertionError("DEX count");
    Properties structural = Resolver.resolve(args[0]);
    for (String key : structural.stringPropertyNames()) {
      if (!Objects.equals(p.getProperty(key), structural.getProperty(key)))
        throw new AssertionError(key);
    }
    Set<String> owners = new HashSet<>();
    for (String v : p.stringPropertyNames()) {
      String[] parts = p.getProperty(v).split("\\|");
      if (parts.length >= 2 && !v.equals("serviceIdPath")) owners.add(parts[0]);
    }
    try (DexIndex d = new DexIndex(new String[] {args[0]}, owners, new String[] {})) {
      for (String key : p.stringPropertyNames()) {
        if (key.equals("serviceIdPath")) continue; // already checked by structural resolution
        String[] parts = p.getProperty(key).split("\\|");
        if (parts.length == 3 && d.defined(parts[0], parts[1], parts[2]) == null)
          throw new AssertionError(key);
        if (parts.length == 2
            && d.clazz(parts[0]).fields.stream().noneMatch(f -> f.name.equals(parts[1])))
          throw new AssertionError(key);
      }
    }
    System.out.println(count + " DEX files and profile verified");
  }
}
