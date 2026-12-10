// This is a test harness for your module
// You should do something interesting in this harness
// to test out the module and to provide instructions
// to users on how to use it by example.


// open a single window
const win = Ti.UI.createWindow();
const label = Ti.UI.createLabel();
win.add(label);
win.open();

// TODO: write your module tests here
import ii_dictate  from 'uk.co.rubiqa.dictate';
Ti.API.info("module is => " + ii_dictate);

label.text = ii_dictate.example();

Ti.API.info("module exampleProp is => " + ii_dictate.exampleProp);
ii_dictate.exampleProp = "This is a test value";

if (Ti.Platform.name == "android") {
	const proxy = ii_dictate.createExample({
		message: "Creating an example Proxy",
		backgroundColor: "red",
		width: 100,
		height: 100,
		top: 100,
		left: 150
	});

	proxy.printMessage("Hello world!");
	proxy.message = "Hi world!.  It's me again.";
	proxy.printMessage("Hello world!");
	win.add(proxy);
}
