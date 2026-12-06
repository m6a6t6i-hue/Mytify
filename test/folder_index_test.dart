import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/folder_index.dart';
void main(){
 test('real nested folders, repeated content and natural file order',(){
   final root=FolderNode.build([
     const FolderLocation('a','10.flac',['Artist','Album'],true),
     const FolderLocation('b','2.flac',['Artist','Album'],true),
     const FolderLocation('a','copy.flac',['Other'],true),
   ]);
   expect(root.at(['Artist','Album'])!.orderedFiles().map((r)=>r.id),['b','a']);
   expect(root.recursiveFiles().length,3);
   expect(root.at(['Missing']),isNull);
 });
 test('natural file sort is deterministic',(){
   final names=['10.flac','2.flac','01.flac']..sort(naturalFileCompare);
   expect(names,['01.flac','2.flac','10.flac']);
 });
}
