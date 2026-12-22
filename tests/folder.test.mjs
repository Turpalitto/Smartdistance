import test from "node:test";
import assert from "node:assert/strict";
import {spawnSync} from "node:child_process";
import {folderArchive} from "../src/folder.ts";
function file(path, data) {
  const f = new File([data], path.split("/").pop());
  return Object.assign(f,{webkitRelativePath:path});
}
test("ZIP paths, CRC and bytes survive partial sequential reads", async () => {
  const zip = folderArchive([file("Книга/а/x.txt","данные"),file("Книга/б/x.txt","two"),file("Книга/empty","")]);
  const chunks = [];
  for(let i=0;i<zip.size;i+=17)
    chunks.push(Buffer.from(await zip.slice(i,Math.min(i+17,zip.size)).arrayBuffer()));
  const bytes = Buffer.concat(chunks);
  assert.equal(bytes.length,zip.size);
  const check = spawnSync("python3",["-c",`import sys,zipfile,io
z=zipfile.ZipFile(io.BytesIO(sys.stdin.buffer.read()))
assert z.testzip() is None
assert z.read("Книга/а/x.txt").decode()=="данные"
assert z.read("Книга/б/x.txt")==b"two"
assert z.read("Книга/empty")==b""`],{input:bytes});
  assert.equal(check.status,0,check.stderr.toString());
});
test("reject ambiguous ZIP paths and case collisions", () => {
  for(const name of ["../x","a/../x","a//x","/a","a/b\\c","a/./x"])
    assert.throws(()=>folderArchive([file(name,"")]));
  assert.throws(()=>folderArchive([file("a/x",""),file("a/X","")]));
});
